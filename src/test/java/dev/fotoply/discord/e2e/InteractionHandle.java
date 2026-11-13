package dev.fotoply.discord.e2e;

import discord4j.core.object.component.Button;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.component.TopLevelMessageComponent;
import discord4j.core.object.entity.Message;
import discord4j.core.spec.InteractionApplicationCommandCallbackSpec;
import discord4j.core.spec.InteractionCallbackSpec;
import discord4j.core.spec.InteractionFollowupCreateSpec;
import discord4j.core.spec.InteractionReplyEditSpec;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * One interaction the scenario sent to the bot, and everything the bot did with it: the initial
 * response (reply, deferred reply, edit of the message the component sits on, deferred edit), later
 * edits and deletion of the reply, and follow-ups. Tests read the bot's answer from here.
 * <p>
 * Discord requires exactly one initial response per interaction. The scenario checks that after
 * every test; a test that deliberately provokes something else declares it with
 * {@link #expectNoInitialResponse} or {@link #expectRepeatedInitialResponses}.
 */
public final class InteractionHandle {

    /** The four ways of answering an interaction first. */
    public enum Response { REPLY, DEFER_REPLY, EDIT, DEFER_EDIT }

    private final FakeDiscord discord;
    private final String id;
    private final String description;
    private final FakeUser user;
    private final FakeChannel channel;
    private final FakeMessage source;
    private FakeDiscord.Tracker tracker;
    private final List<Response> initialResponses = Collections.synchronizedList(new ArrayList<>());
    private final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    private final List<FakeMessage> followups = Collections.synchronizedList(new ArrayList<>());
    private volatile FakeMessage reply;
    private volatile String noResponseReason;
    private volatile String repeatedResponsesReason;
    private final List<String> problems = Collections.synchronizedList(new ArrayList<>());

    InteractionHandle(FakeDiscord discord, String id, String description, FakeUser user, FakeChannel channel, FakeMessage source) {
        this.discord = discord;
        this.id = id;
        this.description = description;
        this.user = user;
        this.channel = channel;
        this.source = source;
    }

    void attach(FakeDiscord.Tracker tracker) {
        this.tracker = tracker;
    }

    // ---------------------------------------------------------------------------------------------
    // What a test reads
    // ---------------------------------------------------------------------------------------------

    public String id() {
        return id;
    }

    public String description() {
        return description;
    }

    public FakeUser user() {
        return user;
    }

    public FakeChannel channel() {
        return channel;
    }

    /** The bot's handler for this interaction, to wait for it or to declare that it may fail. */
    public FakeDiscord.Tracker handler() {
        return tracker;
    }

    /** How the bot first answered; empty when it did not. */
    public Optional<Response> initialResponse() {
        synchronized (initialResponses) {
            return initialResponses.stream().findFirst();
        }
    }

    /** How many times the bot tried to answer first (Discord only accepts the first). */
    public int initialResponseCount() {
        return initialResponses.size();
    }

    /**
     * The message the user sees as the bot's answer: the reply the bot created for a reply or deferred reply, or
     * the message the component sits on for an edit or deferred edit. Fails when the bot did not answer.
     */
    public FakeMessage message() {
        Response first = initialResponse().orElseThrow(() -> new AssertionError(
                "The bot never answered " + description + "; calls: " + calls));
        return switch (first) {
            case REPLY, DEFER_REPLY -> reply;
            case EDIT, DEFER_EDIT -> {
                if (source == null) {
                    throw new AssertionError(description + " has no source message to show the bot's edit on");
                }
                yield source;
            }
        };
    }

    /** The message the bot created with a reply or deferred reply; fails for edits and deferred edits. */
    public FakeMessage reply() {
        if (reply == null) {
            throw new AssertionError("The bot did not reply to " + description + " with a new message; its response was "
                    + initialResponse().map(Enum::name).orElse("none") + "; calls: " + calls);
        }
        return reply;
    }

    public boolean isEphemeral() {
        return message().isEphemeral();
    }

    /** What the answer says right now. */
    public String content() {
        return message().content();
    }

    public List<TopLevelMessageComponent> components() {
        return message().components();
    }

    public List<Button> buttons() {
        return message().buttons();
    }

    public List<SelectMenu> selectMenus() {
        return message().selectMenus();
    }

    /** The follow-up messages the bot created, oldest first. */
    public List<FakeMessage> followups() {
        synchronized (followups) {
            return List.copyOf(followups);
        }
    }

    /** What the bot did with the interaction, in order, for failure messages and for tests of the exact sequence. */
    public List<String> calls() {
        synchronized (calls) {
            return List.copyOf(calls);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Declarations: what this test deliberately provokes
    // ---------------------------------------------------------------------------------------------

    /** Declares that the bot is expected not to answer this interaction at all; say what it does instead. */
    public InteractionHandle expectNoInitialResponse(String reason) {
        this.noResponseReason = reason;
        return this;
    }

    /** Declares that the bot is expected to try to answer this interaction more than once. */
    public InteractionHandle expectRepeatedInitialResponses(String reason) {
        this.repeatedResponsesReason = reason;
        return this;
    }

    // ---------------------------------------------------------------------------------------------
    // What the bot does (called by the event subclasses)
    // ---------------------------------------------------------------------------------------------

    Mono<Void> reply(InteractionApplicationCommandCallbackSpec spec) {
        return Mono.defer(() -> {
            boolean ephemeral = spec.ephemeral().toOptional().orElse(false);
            Optional<Mono<Void>> refused = beginInitialResponse(Response.REPLY, "reply" + (ephemeral ? " (ephemeral)" : "") + ": " + spec.content().toOptional().orElse("<no content>"));
            if (refused.isPresent()) {
                return refused.get();
            }
            if (spec.content().isAbsent() && spec.components().isAbsent() && spec.embeds().isAbsent() && spec.files().isEmpty()) {
                return invalid("an empty reply");
            }
            Optional<String> invalid = FakeMessage.validate(spec.content().toOptional().orElse(null),
                    spec.components().toOptional().orElse(List.of()), spec.files().size() + spec.fileSpoilers().size());
            if (invalid.isPresent()) {
                return invalid(invalid.get());
            }
            FakeMessage created = newReplyMessage(ephemeral);
            created.applyReply(spec);
            this.reply = created;
            return Mono.<Void>empty();
        });
    }

    Mono<Void> deferReply(InteractionCallbackSpec spec) {
        return Mono.defer(() -> {
            boolean ephemeral = spec.ephemeral().toOptional().orElse(false);
            Optional<Mono<Void>> refused = beginInitialResponse(Response.DEFER_REPLY, "deferReply" + (ephemeral ? " (ephemeral)" : ""));
            if (refused.isPresent()) {
                return refused.get();
            }
            FakeMessage created = newReplyMessage(ephemeral);
            created.applyDeferral();
            this.reply = created;
            return Mono.<Void>empty();
        });
    }

    Mono<Void> edit(InteractionApplicationCommandCallbackSpec spec) {
        return Mono.defer(() -> {
            Optional<Mono<Void>> refused = beginInitialResponse(Response.EDIT, "edit: " + spec.content().toOptional().orElse("<content unchanged>"));
            if (refused.isPresent()) {
                return refused.get();
            }
            if (source == null) {
                return invalid("an edit of the component's message, but this interaction carries no message");
            }
            Optional<String> invalid = FakeMessage.validate(
                    spec.content().isAbsent() ? source.content() : spec.content().get(),
                    spec.components().isAbsent() ? source.components() : spec.components().get(),
                    spec.files().size() + spec.fileSpoilers().size());
            if (invalid.isPresent()) {
                return invalid(invalid.get());
            }
            source.applyUpdate(spec);
            return Mono.<Void>empty();
        });
    }

    Mono<Void> deferEdit(InteractionCallbackSpec spec) {
        return Mono.defer(() -> {
            Optional<Mono<Void>> refused = beginInitialResponse(Response.DEFER_EDIT, "deferEdit");
            return refused.orElseGet(Mono::empty);
        });
    }

    Mono<Message> editReply(InteractionReplyEditSpec spec) {
        return Mono.defer(() -> {
            FakeMessage target = replyTarget("editReply");
            if (target == null) {
                return Mono.error(DiscordRestError.unknownWebhook());
            }
            calls.add("editReply: " + spec.content().toOptional().map(text -> text.orElse("<cleared>")).orElse("<content unchanged>"));
            if (target.isDeleted()) {
                return Mono.error(DiscordRestError.unknownMessage());
            }
            Optional<String> invalid = FakeMessage.validate(
                    spec.content().isAbsent() ? target.content() : spec.content().get().orElse(null),
                    spec.components().isAbsent() ? target.components() : spec.components().get().orElse(List.of()),
                    spec.files().size() + spec.fileSpoilers().size());
            if (invalid.isPresent()) {
                problems.add("Discord would reject the editReply of " + description + ": " + invalid.get());
                return Mono.error(DiscordRestError.invalidFormBody(invalid.get()));
            }
            target.applyReplyEdit(spec);
            return Mono.just(target.mock());
        });
    }

    Mono<Void> deleteReply() {
        return Mono.defer(() -> {
            FakeMessage target = replyTarget("deleteReply");
            if (target == null) {
                return Mono.error(DiscordRestError.unknownWebhook());
            }
            calls.add("deleteReply");
            if (target.isDeleted()) {
                return Mono.error(DiscordRestError.unknownMessage());
            }
            if (target.deleteFailure() != null) {
                return Mono.error(target.deleteFailure());
            }
            target.markDeleted();
            return Mono.<Void>empty();
        });
    }

    Mono<Message> createFollowup(InteractionFollowupCreateSpec spec) {
        return Mono.defer(() -> {
            if (initialResponses.isEmpty()) {
                problems.add("The bot created a follow-up to " + description + " before answering it");
                return Mono.error(DiscordRestError.unknownWebhook());
            }
            boolean ephemeral = spec.ephemeral().toOptional().orElse(false);
            calls.add("followup" + (ephemeral ? " (ephemeral)" : "") + ": " + spec.content().toOptional().orElse("<no content>"));
            Optional<String> invalid = FakeMessage.validate(spec.content().toOptional().orElse(null),
                    spec.components().toOptional().orElse(List.of()), spec.files().size() + spec.fileSpoilers().size());
            if (invalid.isPresent()) {
                problems.add("Discord would reject the follow-up to " + description + ": " + invalid.get());
                return Mono.error(DiscordRestError.invalidFormBody(invalid.get()));
            }
            FakeMessage created = newReplyMessage(ephemeral);
            created.applyFollowup(spec);
            followups.add(created);
            return Mono.just(created.mock());
        });
    }

    /** Anything else the event could do (modals, followup edits, the deprecated acknowledge methods...) is not modelled. */
    Strict.UnmodelledCallError unmodelled(String what) {
        calls.add("unmodelled: " + what);
        return discord.unmodelled(description, what);
    }

    // ---------------------------------------------------------------------------------------------
    // Checks
    // ---------------------------------------------------------------------------------------------

    /** What is wrong with the way the bot handled this interaction; empty when it did what Discord requires. */
    List<String> invariantProblems() {
        List<String> found = new ArrayList<>(problems);
        int answers = initialResponses.size();
        if (answers == 0 && noResponseReason == null) {
            found.add(description + " was never answered: Discord shows the user \"This interaction failed\". calls: " + calls());
        }
        if (answers > 0 && noResponseReason != null) {
            found.add(description + " was declared unanswered (" + noResponseReason + ") but the bot answered it: " + calls());
        }
        if (answers > 1 && repeatedResponsesReason == null) {
            found.add(description + " received " + answers + " initial responses, Discord accepts exactly one: " + calls());
        }
        if (answers == 1 && repeatedResponsesReason != null) {
            found.add(description + " was declared to be answered repeatedly (" + repeatedResponsesReason + ") but it was answered once");
        }
        if (tracker != null && !tracker.isDone()) {
            found.add("The bot's handler for " + description + " never finished");
        }
        return found;
    }

    private Optional<Mono<Void>> beginInitialResponse(Response kind, String call) {
        calls.add(call);
        boolean already;
        synchronized (initialResponses) {
            already = !initialResponses.isEmpty();
            initialResponses.add(kind);
        }
        if (already) {
            return Optional.of(Mono.error(DiscordRestError.alreadyAcknowledged()));
        }
        return Optional.empty();
    }

    private Mono<Void> invalid(String detail) {
        problems.add("Discord would reject the response of the bot to " + description + ": " + detail);
        return Mono.error(DiscordRestError.invalidFormBody(detail));
    }

    private FakeMessage newReplyMessage(boolean ephemeral) {
        FakeMessage message = new FakeMessage(discord, channel.newMessageId(), channel, FakeDiscord.BOT_USER_ID, ephemeral);
        if (!ephemeral) {
            channel.adopt(message);
        }
        return message;
    }

    /** The message editReply and deleteReply act on, or null (after recording the problem) when nothing was answered yet. */
    private FakeMessage replyTarget(String operation) {
        Optional<Response> first = initialResponse();
        if (first.isEmpty()) {
            problems.add("The bot called " + operation + " on " + description + " before answering it");
            calls.add(operation + " before any response");
            return null;
        }
        return switch (first.get()) {
            case REPLY, DEFER_REPLY -> reply;
            case EDIT, DEFER_EDIT -> {
                if (source == null) {
                    problems.add("The bot called " + operation + " on " + description + ", which carries no message");
                    yield null;
                }
                yield source;
            }
        };
    }

    List<FakeMessage> ownMessages() {
        List<FakeMessage> messages = new ArrayList<>();
        if (reply != null) {
            messages.add(reply);
        }
        messages.addAll(followups());
        return messages;
    }

    @Override
    public String toString() {
        return "InteractionHandle{" + description + "}";
    }
}
