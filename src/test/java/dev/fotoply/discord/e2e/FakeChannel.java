package dev.fotoply.discord.e2e;

import discord4j.common.util.Snowflake;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.Category;
import discord4j.core.object.entity.channel.Channel;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.object.entity.channel.PrivateChannel;
import discord4j.core.spec.MessageCreateSpec;
import discord4j.core.spec.MessageEditSpec;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A channel: a guild text channel, a direct-message channel or a category (which cannot carry
 * messages). It holds the messages posted in it, the members who can see it, the permissions of
 * those members, and the failures a test wants Discord to produce.
 */
public final class FakeChannel {

    public enum Kind { GUILD_TEXT, DIRECT_MESSAGE, CATEGORY }

    private final FakeDiscord discord;
    private final String id;
    private final FakeGuild guild;
    private final Kind kind;
    private final List<FakeMessage> messages = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, FakeMember> visibleMembers = new LinkedHashMap<>();
    private final Map<String, PermissionSet> permissionOverrides = new LinkedHashMap<>();
    private final Deque<String> forcedMessageIds = new ArrayDeque<>();
    private volatile boolean deleted;
    private volatile boolean lookupsEmpty;
    private volatile RuntimeException membersFailure;
    private volatile RuntimeException postFailure;
    private volatile RuntimeException nextPostFailure;
    private volatile RuntimeException messageLookupFailure;
    private final Channel mock;

    FakeChannel(FakeDiscord discord, String id, FakeGuild guild, Kind kind) {
        this.discord = discord;
        this.id = id;
        this.guild = guild;
        this.kind = kind;
        this.mock = buildMock();
    }

    // ---------------------------------------------------------------------------------------------
    // What a test reads
    // ---------------------------------------------------------------------------------------------

    public String id() {
        return id;
    }

    /** The guild of a guild channel; fails for a direct-message channel. */
    public FakeGuild guild() {
        if (guild == null) {
            throw new IllegalStateException("Channel " + id + " is a direct-message channel and has no guild");
        }
        return guild;
    }

    public Kind kind() {
        return kind;
    }

    /** The messages in the channel that have not been deleted, oldest first; ephemeral replies are not among them. */
    public List<FakeMessage> messages() {
        synchronized (messages) {
            return messages.stream().filter(message -> !message.isDeleted()).toList();
        }
    }

    /** Every message ever posted in the channel, deleted ones included. */
    public List<FakeMessage> allMessages() {
        synchronized (messages) {
            return List.copyOf(messages);
        }
    }

    /** The messages the bot wrote, not deleted, oldest first. */
    public List<FakeMessage> botMessages() {
        return messages().stream().filter(FakeMessage::isFromBot).toList();
    }

    public FakeMessage lastMessage() {
        List<FakeMessage> live = messages();
        if (live.isEmpty()) {
            throw new AssertionError("Channel " + id + " has no messages");
        }
        return live.getLast();
    }

    /** The message with this id, deleted or not. */
    public FakeMessage message(String messageId) {
        return allMessages().stream().filter(message -> message.id().equals(messageId)).findFirst()
                .orElseThrow(() -> new AssertionError("Channel " + id + " has no message " + messageId + "; it has "
                        + allMessages().stream().map(FakeMessage::id).toList()));
    }

    public boolean isDeleted() {
        return deleted;
    }

    boolean answersLookupsWithNothing() {
        return lookupsEmpty;
    }

    // ---------------------------------------------------------------------------------------------
    // What a test sets up
    // ---------------------------------------------------------------------------------------------

    /** Makes the user a member of the guild who can see this channel; returns the membership to refine it. */
    public FakeMember member(String userId, String... roleIds) {
        FakeMember member = guild().member(userId).withRoles(roleIds);
        visibleMembers.put(userId, member);
        return member;
    }

    /** Lists an existing guild member among those who can see this channel. */
    public FakeChannel addMember(FakeMember member) {
        visibleMembers.put(member.id(), member);
        return this;
    }

    void forget(String userId) {
        visibleMembers.remove(userId);
    }

    public List<FakeMember> members() {
        return List.copyOf(visibleMembers.values());
    }

    /** Overrides what {@code getEffectivePermissions} answers for this user in this channel. */
    public FakeChannel permissions(String userId, PermissionSet permissions) {
        permissionOverrides.put(userId, permissions);
        return this;
    }

    /** The next message posted in this channel gets exactly this id (for tests that compare with a stored id). */
    public FakeChannel nextMessageId(String messageId) {
        forcedMessageIds.add(messageId);
        return this;
    }

    /** A message someone other than the bot wrote in the channel. */
    public FakeMessage userMessage(String userId, String text) {
        FakeMessage message = new FakeMessage(discord, takeMessageId(), this, userId, false);
        message.applyCreate(MessageCreateSpec.builder().content(text).build());
        messages.add(message);
        return message;
    }

    /**
     * A message the bot posted before the scenario began (for example the message of a poll that is already in
     * the store), with the content and components it was posted with.
     */
    public FakeMessage botMessage(String text, List<? extends discord4j.core.object.component.TopLevelMessageComponent> components) {
        FakeMessage message = new FakeMessage(discord, takeMessageId(), this, FakeDiscord.BOT_USER_ID, false);
        message.applyCreate(MessageCreateSpec.builder().content(text).components(components).build());
        messages.add(message);
        return message;
    }

    /** Listing the members of this channel fails with {@code error}; {@code null} lifts the failure. */
    public FakeChannel failMembersWith(RuntimeException error) {
        this.membersFailure = error;
        return this;
    }

    /** Every attempt to post a message here fails with {@code error}; {@code null} lifts the failure. */
    public FakeChannel failPostingWith(RuntimeException error) {
        this.postFailure = error;
        return this;
    }

    /** Only the next attempt to post a message here fails. */
    public FakeChannel failNextPostWith(RuntimeException error) {
        this.nextPostFailure = error;
        return this;
    }

    /** Fetching a message of this channel fails with {@code error} (instead of "Unknown Message"); {@code null} lifts it. */
    public FakeChannel failMessageLookupWith(RuntimeException error) {
        this.messageLookupFailure = error;
        return this;
    }

    /**
     * Looking this channel up by id answers an empty result instead of the channel. Real Discord4J fails with
     * "Unknown Channel" for a channel it cannot reach and never answers empty, but the bot defends against an
     * empty answer, so a test of that defence needs it.
     */
    public FakeChannel answerLookupsWithNothing() {
        this.lookupsEmpty = true;
        return this;
    }

    /** Removes the channel from Discord: lookups fail with "Unknown Channel" and posting into it is an error. */
    public FakeChannel delete() {
        this.deleted = true;
        return this;
    }

    // ---------------------------------------------------------------------------------------------
    // What the bot does through the mock (package-private)
    // ---------------------------------------------------------------------------------------------

    Channel mock() {
        return mock;
    }

    private String takeMessageId() {
        String forced = forcedMessageIds.pollFirst();
        return forced != null ? forced : discord.nextSnowflake();
    }

    private Mono<Message> createMessage(MessageCreateSpec spec) {
        return Mono.defer(() -> {
            if (deleted) {
                discord.violation("The bot posted a message into channel " + id + ", which does not exist (any more): "
                        + spec.content().toOptional().orElse("<no content>"));
                return Mono.error(DiscordRestError.unknownChannel());
            }
            RuntimeException once = nextPostFailure;
            if (once != null) {
                nextPostFailure = null;
                return Mono.error(once);
            }
            if (postFailure != null) {
                return Mono.error(postFailure);
            }
            Optional<String> invalid = FakeMessage.validate(spec.content().toOptional().orElse(null),
                    spec.components().toOptional().orElse(List.of()), spec.files().size() + spec.fileSpoilers().size());
            if (invalid.isPresent()) {
                discord.violation("Discord would reject the message the bot posted into channel " + id + ": " + invalid.get());
                return Mono.error(DiscordRestError.invalidFormBody(invalid.get()));
            }
            if (spec.content().isAbsent() && spec.components().isAbsent() && spec.files().isEmpty() && spec.embeds().isAbsent()) {
                discord.violation("The bot posted an empty message into channel " + id);
                return Mono.error(DiscordRestError.invalidFormBody("Cannot send an empty message"));
            }
            FakeMessage message = new FakeMessage(discord, takeMessageId(), this, FakeDiscord.BOT_USER_ID, false);
            message.applyCreate(spec);
            messages.add(message);
            return Mono.just(message.mock());
        });
    }

    /** Called for ephemeral and public interaction replies, which Discord stores outside the normal posting path. */
    void adopt(FakeMessage message) {
        messages.add(message);
    }

    String newMessageId() {
        return takeMessageId();
    }

    Mono<Message> editMessage(FakeMessage message, MessageEditSpec spec) {
        if (message.editFailure() != null) {
            return Mono.error(message.editFailure());
        }
        if (message.isDeleted()) {
            return Mono.error(DiscordRestError.unknownMessage());
        }
        Optional<String> invalid = FakeMessage.validate(spec.content().isAbsent() ? message.content() : spec.content().get().orElse(null),
                spec.components().isAbsent() ? message.components() : spec.components().get().orElse(List.of()),
                spec.files().size() + spec.fileSpoilers().size());
        if (invalid.isPresent()) {
            discord.violation("Discord would reject the edit the bot made to message " + message.id() + ": " + invalid.get());
            return Mono.error(DiscordRestError.invalidFormBody(invalid.get()));
        }
        message.applyEdit(spec);
        return Mono.just(message.mock());
    }

    Mono<Void> deleteMessage(FakeMessage message) {
        if (message.deleteFailure() != null) {
            return Mono.error(message.deleteFailure());
        }
        if (message.isDeleted()) {
            return Mono.error(DiscordRestError.unknownMessage());
        }
        message.markDeleted();
        return Mono.empty();
    }

    private Mono<Message> getMessageById(Snowflake messageId) {
        return Mono.defer(() -> {
            if (messageLookupFailure != null) {
                return Mono.error(messageLookupFailure);
            }
            synchronized (messages) {
                return messages.stream()
                        .filter(message -> message.id().equals(messageId.asString()) && !message.isDeleted())
                        .findFirst()
                        .map(message -> Mono.just(message.mock()))
                        .orElseGet(() -> Mono.error(DiscordRestError.unknownMessage()));
            }
        });
    }

    private PermissionSet effectivePermissions(String userId) {
        PermissionSet override = permissionOverrides.get(userId);
        if (override != null) {
            return override;
        }
        FakeMember member = guild.membersById().get(userId);
        if (member == null) {
            return PermissionSet.none();
        }
        return member.basePermissions().contains(Permission.ADMINISTRATOR) ? PermissionSet.all() : member.basePermissions();
    }

    private Channel buildMock() {
        String name = "channel " + id;
        return switch (kind) {
            case GUILD_TEXT -> Strict.mockOf(discord, GuildMessageChannel.class, name)
                    .on("getId()", invocation -> Snowflake.of(id))
                    .on("getGuildId()", invocation -> Snowflake.of(guild.id()))
                    .on("getGuild()", invocation -> Mono.defer(() -> guild.lookupFailure() != null
                            ? Mono.error(guild.lookupFailure())
                            : Mono.just(guild.mock())))
                    .on("getMembers()", invocation -> Flux.defer(() -> membersFailure != null
                            ? Flux.error(membersFailure)
                            : Flux.fromIterable(visibleMembers.values()).map(FakeMember::toMember)))
                    .on("getMessageById(Snowflake)", invocation -> getMessageById(invocation.getArgument(0)))
                    .on("getEffectivePermissions(Snowflake)", invocation ->
                            Mono.just(effectivePermissions(((Snowflake) invocation.getArgument(0)).asString())))
                    .on("createMessage(MessageCreateSpec)", invocation -> createMessage(invocation.getArgument(0)))
                    .real("createMessage(String)")
                    .build();
            case DIRECT_MESSAGE -> Strict.mockOf(discord, PrivateChannel.class, name)
                    .on("getId()", invocation -> Snowflake.of(id))
                    .on("getMessageById(Snowflake)", invocation -> getMessageById(invocation.getArgument(0)))
                    .on("createMessage(MessageCreateSpec)", invocation -> createMessage(invocation.getArgument(0)))
                    .real("createMessage(String)")
                    .build();
            case CATEGORY -> Strict.mockOf(discord, Category.class, name)
                    .on("getId()", invocation -> Snowflake.of(id))
                    .build();
        };
    }

    @Override
    public String toString() {
        return "FakeChannel{" + id + ", " + kind + "}";
    }
}
