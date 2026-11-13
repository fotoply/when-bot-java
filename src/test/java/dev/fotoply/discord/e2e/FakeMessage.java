package dev.fotoply.discord.e2e;

import discord4j.common.util.Snowflake;
import discord4j.core.object.component.ActionComponent;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.BaseMessageComponent;
import discord4j.core.object.component.Button;
import discord4j.core.object.component.MessageComponent;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.component.TopLevelMessageComponent;
import discord4j.core.object.entity.Message;
import discord4j.core.spec.InteractionApplicationCommandCallbackSpec;
import discord4j.core.spec.InteractionFollowupCreateSpec;
import discord4j.core.spec.InteractionReplyEditSpec;
import discord4j.core.spec.MessageCreateFields;
import discord4j.core.spec.MessageCreateSpec;
import discord4j.core.spec.MessageEditSpec;
import discord4j.discordjson.json.MessageReferenceData;
import discord4j.discordjson.possible.Possible;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * A message as Discord holds it: who wrote it, what it says, its components and files, whether it
 * answers another message, whether it was deleted, and every revision it went through. Messages
 * the bot posts into a channel live in {@link FakeChannel#messages()}; ephemeral interaction
 * replies live only in their {@link InteractionHandle}.
 */
public final class FakeMessage {

    /** A file attached to a message, read in full when the bot posted it. */
    public record File(String name, byte[] bytes) {
    }

    /** One state of a message: its creation or one of its edits. */
    public record Revision(String change, String content, List<TopLevelMessageComponent> components, List<File> files) {
    }

    static final int CONTENT_LIMIT = 2000;

    private final FakeDiscord discord;
    private final String id;
    private final FakeChannel channel;
    private final String authorId;
    private final boolean ephemeral;
    private String content;
    private List<TopLevelMessageComponent> components = List.of();
    private List<File> files = List.of();
    private MessageReferenceData messageReference;
    private Object createSpec;
    private boolean deleted;
    private boolean thinking;
    private RuntimeException editFailure;
    private RuntimeException deleteFailure;
    private final List<Revision> history = new ArrayList<>();
    private final Message mock;

    FakeMessage(FakeDiscord discord, String id, FakeChannel channel, String authorId, boolean ephemeral) {
        this.discord = discord;
        this.id = id;
        this.channel = channel;
        this.authorId = authorId;
        this.ephemeral = ephemeral;
        this.mock = buildMock();
    }

    // ---------------------------------------------------------------------------------------------
    // What a test reads
    // ---------------------------------------------------------------------------------------------

    public String id() {
        return id;
    }

    public FakeChannel channel() {
        return channel;
    }

    public String authorId() {
        return authorId;
    }

    public boolean isFromBot() {
        return FakeDiscord.BOT_USER_ID.equals(authorId);
    }

    /** The text of the message; {@code null} for a deferred reply that was never filled in. */
    public String content() {
        return content;
    }

    public List<TopLevelMessageComponent> components() {
        return components;
    }

    public List<File> files() {
        return files;
    }

    public List<String> fileNames() {
        return files.stream().map(File::name).toList();
    }

    /** What the message answers, when the bot posted it as a reply. */
    public Optional<MessageReferenceData> messageReference() {
        return Optional.ofNullable(messageReference);
    }

    public boolean isDeleted() {
        return deleted;
    }

    public boolean isEphemeral() {
        return ephemeral;
    }

    /** True while the message is a deferred reply that has not been filled in ("the bot is thinking"). */
    public boolean isThinking() {
        return thinking;
    }

    /** Every state the message went through, oldest first; the first one is its creation. */
    public List<Revision> history() {
        return List.copyOf(history);
    }

    /** The complete spec the bot created the message with (a {@code MessageCreateSpec} or interaction callback spec). */
    public Object createSpec() {
        return createSpec;
    }

    /** All buttons on the message, in order. */
    public List<Button> buttons() {
        return flatten(components).stream().filter(Button.class::isInstance).map(Button.class::cast).toList();
    }

    /** All select menus on the message, in order. */
    public List<SelectMenu> selectMenus() {
        return flatten(components).stream().filter(SelectMenu.class::isInstance).map(SelectMenu.class::cast).toList();
    }

    /** The one button whose custom id starts with {@code prefix}; fails when there is none or several. */
    public Button button(String customIdPrefix) {
        List<Button> matching = buttons().stream()
                .filter(button -> customIdOf(button).startsWith(customIdPrefix))
                .toList();
        if (matching.size() != 1) {
            throw new AssertionError("Expected exactly one button with a custom id starting with '" + customIdPrefix
                    + "' on message " + id + " but found " + matching.size() + " among " + customIds());
        }
        return matching.getFirst();
    }

    /** The one button whose custom id starts with {@code prefix} and ends with {@code suffix}. */
    public Button button(String customIdPrefix, String customIdSuffix) {
        List<Button> matching = buttons().stream()
                .filter(button -> customIdOf(button).startsWith(customIdPrefix) && customIdOf(button).endsWith(customIdSuffix))
                .toList();
        if (matching.size() != 1) {
            throw new AssertionError("Expected exactly one button '" + customIdPrefix + "...' ending in '" + customIdSuffix
                    + "' on message " + id + " but found " + matching.size() + " among " + customIds());
        }
        return matching.getFirst();
    }

    /** The custom ids of every button and select menu on the message. */
    public List<String> customIds() {
        return flatten(components).stream()
                .filter(ActionComponent.class::isInstance)
                .map(component -> customIdOf((ActionComponent) component))
                .toList();
    }

    @Override
    public String toString() {
        return "FakeMessage{id=" + id + ", channel=" + channel.id() + ", author=" + authorId
                + (ephemeral ? ", ephemeral" : "") + (deleted ? ", deleted" : "") + ", content=" + abbreviate(content) + "}";
    }

    // ---------------------------------------------------------------------------------------------
    // Failure injection
    // ---------------------------------------------------------------------------------------------

    /** Every later edit of this message fails with {@code error}; {@code null} lifts the failure. */
    public FakeMessage failEditsWith(RuntimeException error) {
        this.editFailure = error;
        return this;
    }

    /** Every later deletion of this message fails with {@code error}; {@code null} lifts the failure. */
    public FakeMessage failDeletionWith(RuntimeException error) {
        this.deleteFailure = error;
        return this;
    }

    // ---------------------------------------------------------------------------------------------
    // What the bot does to it (package-private, called by the channel, the mock and the interactions)
    // ---------------------------------------------------------------------------------------------

    Message mock() {
        return mock;
    }

    /** Checks what Discord checks before it accepts a message; the error detail, or empty when it is fine. */
    static Optional<String> validate(String content, List<? extends BaseMessageComponent> components, int fileCount) {
        if (content != null && content.length() > CONTENT_LIMIT) {
            return Optional.of("content is " + content.length() + " characters, the limit is " + CONTENT_LIMIT);
        }
        if (fileCount > 10) {
            return Optional.of(fileCount + " files, the limit is 10");
        }
        if (components.size() > 5) {
            return Optional.of(components.size() + " top-level components, the limit is 5 action rows");
        }
        Set<String> customIds = new HashSet<>();
        for (BaseMessageComponent component : components) {
            if (!(component instanceof ActionRow row)) {
                continue;
            }
            List<MessageComponent> children = row.getChildren();
            long selects = children.stream().filter(SelectMenu.class::isInstance).count();
            long buttons = children.stream().filter(Button.class::isInstance).count();
            if (children.isEmpty()) {
                return Optional.of("an action row without components");
            }
            if (selects > 0 && (selects > 1 || buttons > 0)) {
                return Optional.of("a select menu must be alone in its action row");
            }
            if (buttons > 5) {
                return Optional.of("an action row with " + buttons + " buttons, the limit is 5");
            }
            for (MessageComponent child : children) {
                if (child instanceof Button button && button.getUrl().isEmpty()) {
                    String customId = customIdOf(button);
                    Optional<String> problem = checkCustomId(customId, customIds);
                    if (problem.isPresent()) {
                        return problem;
                    }
                    if (button.getLabel().map(label -> label.length() > 80).orElse(false)) {
                        return Optional.of("button label longer than 80 characters on " + customId);
                    }
                } else if (child instanceof SelectMenu menu) {
                    Optional<String> problem = checkCustomId(customIdOf(menu), customIds);
                    if (problem.isPresent()) {
                        return problem;
                    }
                    problem = checkSelectMenu(menu);
                    if (problem.isPresent()) {
                        return problem;
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> checkCustomId(String customId, Set<String> seen) {
        if (customId.isEmpty() || customId.length() > 100) {
            return Optional.of("custom id '" + customId + "' must be 1-100 characters");
        }
        if (!seen.add(customId)) {
            return Optional.of("custom id '" + customId + "' is used twice in one message");
        }
        return Optional.empty();
    }

    private static Optional<String> checkSelectMenu(SelectMenu menu) {
        if (menu.getOptions().isEmpty() || menu.getOptions().size() > 25) {
            return Optional.of("select menu " + menu.getCustomId() + " has " + menu.getOptions().size() + " options, needs 1-25");
        }
        for (SelectMenu.Option option : menu.getOptions()) {
            if (option.getLabel().isEmpty() || option.getLabel().length() > 100
                    || option.getValue().isEmpty() || option.getValue().length() > 100) {
                return Optional.of("select option '" + option.getLabel() + "'/'" + option.getValue() + "' needs a label and a value of 1-100 characters");
            }
        }
        if (menu.getMaxValues() < 1 || menu.getMaxValues() > 25 || menu.getMinValues() < 0 || menu.getMinValues() > 25
                || menu.getMinValues() > menu.getMaxValues()) {
            return Optional.of("select menu " + menu.getCustomId() + " has min " + menu.getMinValues() + " / max " + menu.getMaxValues());
        }
        return Optional.empty();
    }

    void applyCreate(MessageCreateSpec spec) {
        this.createSpec = spec;
        this.content = spec.content().toOptional().orElse(null);
        this.components = spec.components().toOptional().orElse(List.of());
        List<File> read = new ArrayList<>();
        spec.files().forEach(file -> read.add(read(file.name(), file.inputStream())));
        spec.fileSpoilers().forEach(file -> read.add(read(file.name(), file.inputStream())));
        this.files = List.copyOf(read);
        this.messageReference = spec.messageReference().toOptional().orElse(null);
        record("created");
    }

    /** A reply to an interaction (or its deferral, with a spec carrying nothing). */
    void applyReply(InteractionApplicationCommandCallbackSpec spec) {
        this.createSpec = spec;
        this.content = spec.content().toOptional().orElse(null);
        this.components = spec.components().toOptional().orElse(List.of());
        List<File> read = new ArrayList<>();
        spec.files().forEach(file -> read.add(read(file.name(), file.inputStream())));
        spec.fileSpoilers().forEach(file -> read.add(read(file.name(), file.inputStream())));
        this.files = List.copyOf(read);
        record("replied");
    }

    void applyDeferral() {
        this.thinking = true;
        record("deferred");
    }

    void applyFollowup(InteractionFollowupCreateSpec spec) {
        this.createSpec = spec;
        this.content = spec.content().toOptional().orElse(null);
        this.components = spec.components().toOptional().orElse(List.of());
        List<File> read = new ArrayList<>();
        spec.files().forEach(file -> read.add(read(file.name(), file.inputStream())));
        spec.fileSpoilers().forEach(file -> read.add(read(file.name(), file.inputStream())));
        this.files = List.copyOf(read);
        record("followed up");
    }

    /** What a component interaction's "edit" response does: fields the bot set replace, the others stay. */
    void applyUpdate(InteractionApplicationCommandCallbackSpec spec) {
        if (!spec.content().isAbsent()) {
            this.content = spec.content().get();
        }
        if (!spec.components().isAbsent()) {
            this.components = spec.components().get();
        }
        if (!spec.files().isEmpty() || !spec.fileSpoilers().isEmpty()) {
            List<File> read = new ArrayList<>(files);
            spec.files().forEach(file -> read.add(read(file.name(), file.inputStream())));
            spec.fileSpoilers().forEach(file -> read.add(read(file.name(), file.inputStream())));
            this.files = List.copyOf(read);
        }
        this.thinking = false;
        record("updated");
    }

    void applyEdit(MessageEditSpec spec) {
        if (!spec.content().isAbsent()) {
            this.content = spec.content().get().orElse(null);
        }
        if (!spec.components().isAbsent()) {
            this.components = spec.components().get().orElse(List.of());
        }
        applyAttachments(spec.attachments(), spec.files(), spec.fileSpoilers());
        this.thinking = false;
        record("edited");
    }

    void applyReplyEdit(InteractionReplyEditSpec spec) {
        if (!spec.content().isAbsent()) {
            this.content = spec.content().get().orElse(null);
        }
        if (!spec.components().isAbsent()) {
            this.components = spec.components().get().orElse(List.of());
        }
        applyAttachments(spec.attachments(), spec.files(), spec.fileSpoilers());
        this.thinking = false;
        record("reply edited");
    }

    private void applyAttachments(Possible<Optional<List<discord4j.core.object.entity.Attachment>>> attachments,
                                  List<MessageCreateFields.File> newFiles,
                                  List<MessageCreateFields.FileSpoiler> newSpoilers) {
        List<File> next = new ArrayList<>(files);
        if (!attachments.isAbsent()) {
            List<discord4j.core.object.entity.Attachment> kept = attachments.get().orElse(List.of());
            if (!kept.isEmpty()) {
                throw discord.unmodelled("Message edit", "keeping some existing attachments (" + kept.size() + " given)");
            }
            next.clear();
        }
        newFiles.forEach(file -> next.add(read(file.name(), file.inputStream())));
        newSpoilers.forEach(file -> next.add(read(file.name(), file.inputStream())));
        this.files = List.copyOf(next);
    }

    private static File read(String name, InputStream stream) {
        try (stream) {
            return new File(name, stream.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void markDeleted() {
        this.deleted = true;
    }

    RuntimeException editFailure() {
        return editFailure;
    }

    RuntimeException deleteFailure() {
        return deleteFailure;
    }

    private void record(String change) {
        history.add(new Revision(change, content, components, files));
    }

    private Message buildMock() {
        return Strict.mockOf(discord, Message.class, "message " + id + " in channel " + channel.id())
                .on("getId()", invocation -> Snowflake.of(id))
                .on("getChannelId()", invocation -> Snowflake.of(channel.id()))
                .on("getContent()", invocation -> content == null ? "" : content)
                .real("edit()")
                .on("edit(MessageEditSpec)", invocation -> {
                    MessageEditSpec spec = invocation.getArgument(0);
                    return Mono.defer(() -> channel.editMessage(this, spec));
                })
                .on("delete()", invocation -> Mono.defer(() -> channel.deleteMessage(this)))
                .build();
    }

    /** The message as Discord would embed it in an interaction (for the message a component sits on, or a resolved target). */
    discord4j.discordjson.json.MessageData toMessageData() {
        FakeUser author = discord.user(authorId.equals(FakeDiscord.BOT_USER_ID) ? FakeDiscord.BOT_USER_ID : authorId);
        return discord4j.discordjson.json.MessageData.builder()
                .id(discord4j.discordjson.Id.of(id))
                .channelId(discord4j.discordjson.Id.of(channel.id()))
                .author(author.toUserData())
                .content(content == null ? "" : content)
                .timestamp("2024-01-01T00:00:00.000000+00:00")
                .editedTimestamp(Optional.empty())
                .tts(false)
                .mentionEveryone(false)
                .pinned(false)
                .type(0)
                .components(Possible.of(components.stream().map(component -> component.getData()).toList()))
                .build();
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    static List<MessageComponent> flatten(List<? extends BaseMessageComponent> components) {
        List<MessageComponent> flat = new ArrayList<>();
        for (BaseMessageComponent component : components) {
            if (component instanceof ActionRow row) {
                flat.addAll(row.getChildren());
            } else if (component instanceof MessageComponent other) {
                flat.add(other);
            }
        }
        return flat;
    }

    static String customIdOf(ActionComponent component) {
        return component.getData().customId().toOptional().orElse("");
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "null";
        }
        String oneLine = text.replace('\n', '|');
        return oneLine.length() <= 60 ? '"' + oneLine + '"' : '"' + oneLine.substring(0, 57) + "...\"";
    }
}
