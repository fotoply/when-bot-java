package dev.fotoply.discord.e2e;

import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.event.domain.interaction.MessageInteractionEvent;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.object.command.Interaction;
import discord4j.core.object.component.Button;
import discord4j.core.object.component.MessageComponent;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.core.spec.InteractionApplicationCommandCallbackSpec;
import discord4j.core.spec.InteractionCallbackSpec;
import discord4j.core.spec.InteractionFollowupCreateSpec;
import discord4j.core.spec.InteractionReplyEditSpec;
import discord4j.discordjson.Id;
import discord4j.discordjson.json.ApplicationCommandInteractionData;
import discord4j.discordjson.json.ApplicationCommandInteractionOptionData;
import discord4j.discordjson.json.ApplicationCommandInteractionResolvedData;
import discord4j.discordjson.json.ImmutableApplicationCommandInteractionData;
import discord4j.discordjson.json.ImmutableInteractionData;
import discord4j.discordjson.json.InteractionApplicationCommandCallbackData;
import discord4j.discordjson.possible.Possible;
import discord4j.gateway.ShardInfo;
import discord4j.rest.util.InteractionResponseType;
import discord4j.rest.util.MultipartRequest;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Builders for what a user does: {@code discord.user("1001").in(channel).slash("when").option(...).emit()},
 * {@code .clicks(button)}, {@code .selects(menu, value)}, {@code .messageCommand("Reopen poll", message)}.
 * <p>
 * The events handed to the bot are real Discord4J events built from real interaction data, so option
 * parsing, custom ids and select values behave as in production. Only the terminal calls that would
 * go to Discord's REST API (reply, deferReply, edit, deferEdit, editReply, deleteReply, createFollowup)
 * are overridden to land in the {@link InteractionHandle}; everything else a handler might call
 * on the event and that is not modelled fails the scenario.
 */
public final class Interactions {

    private static final int APPLICATION_COMMAND = 2;
    private static final int MESSAGE_COMPONENT = 3;
    private static final int CHAT_INPUT = 1;
    private static final int MESSAGE_CONTEXT_COMMAND = 3;
    private static final int BUTTON = 2;
    private static final int STRING_SELECT = 3;

    private Interactions() {
    }

    /** A user standing in a channel, about to do something. */
    public static final class UserInChannel {
        private final FakeDiscord discord;
        private final FakeUser user;
        private final FakeChannel channel;

        UserInChannel(FakeDiscord discord, FakeUser user, FakeChannel channel) {
            this.discord = discord;
            this.user = user;
            this.channel = channel;
        }

        /** Runs the slash command {@code /name}. */
        public SlashBuilder slash(String name) {
            return new SlashBuilder(this, name);
        }

        /** Clicks a button the bot rendered; the message it sits on is found among the messages the bot posted. */
        public ComponentBuilder clicks(Button button) {
            requireEnabled(button);
            return new ComponentBuilder(this, locate(button.getData().customId().toOptional().orElseThrow(), "button"),
                    ComponentBuilder.Kind.BUTTON, MessageFixture.customId(button), List.of(), null);
        }

        /** Clicks a button on a specific message. */
        public ComponentBuilder clicks(FakeMessage message, Button button) {
            requireOn(message, MessageFixture.customId(button));
            requireEnabled(button);
            return new ComponentBuilder(this, message, ComponentBuilder.Kind.BUTTON, MessageFixture.customId(button), List.of(), null);
        }

        /** Chooses {@code values} in a select menu the bot rendered; fails when the user could not have chosen them. */
        public ComponentBuilder selects(SelectMenu menu, String... values) {
            return selects(locate(MessageFixture.customId(menu), "select menu"), menu, values);
        }

        /** Chooses {@code values} in a select menu of a specific message (for example a bot reply held by an {@link InteractionHandle}). */
        public ComponentBuilder selects(FakeMessage message, SelectMenu menu, String... values) {
            requireOn(message, MessageFixture.customId(menu));
            if (menu.isDisabled()) {
                throw new AssertionError("A disabled select menu cannot be used: " + MessageFixture.customId(menu));
            }
            List<String> chosen = List.of(values);
            List<String> offered = menu.getOptions().stream().map(SelectMenu.Option::getValue).toList();
            if (chosen.size() < menu.getMinValues() || chosen.size() > menu.getMaxValues()) {
                throw new AssertionError("The menu " + MessageFixture.customId(menu) + " allows " + menu.getMinValues() + "-"
                        + menu.getMaxValues() + " values, a user cannot send " + chosen.size()
                        + "; use forgedSelect to test a client that bypasses the checks");
            }
            if (!offered.containsAll(chosen)) {
                throw new AssertionError("The menu " + MessageFixture.customId(menu) + " offers " + offered + ", a user cannot choose "
                        + chosen + "; use forgedSelect to test a client that bypasses the checks");
            }
            return new ComponentBuilder(this, message, ComponentBuilder.Kind.SELECT, MessageFixture.customId(menu), chosen, null);
        }

        /**
         * Sends a select interaction the way no honest Discord client would: a custom id the test wrote by hand
         * (legacy, tampered) or values the menu never offered. For tests that are about exactly that.
         */
        public ComponentBuilder forgedSelect(String customId, String reason, String... values) {
            return new ComponentBuilder(this, null, ComponentBuilder.Kind.SELECT, customId, List.of(values), reason);
        }

        /** Like {@link #forgedSelect(String, String, String...)}, for the values a menu did not offer but with the message it sits on. */
        public ComponentBuilder forgedSelect(FakeMessage message, SelectMenu menu, String reason, String... values) {
            return new ComponentBuilder(this, message, ComponentBuilder.Kind.SELECT, MessageFixture.customId(menu), List.of(values), reason);
        }

        /** Sends a button click with a custom id the test wrote by hand (malformed, legacy). */
        public ComponentBuilder forgedClick(String customId, String reason) {
            return new ComponentBuilder(this, null, ComponentBuilder.Kind.BUTTON, customId, List.of(), reason);
        }

        /** Runs a message context-menu command such as "Reopen poll" on {@code target}. */
        public MessageCommandBuilder messageCommand(String commandName, FakeMessage target) {
            return new MessageCommandBuilder(this, commandName, target);
        }

        private static void requireEnabled(Button button) {
            if (button.isDisabled()) {
                throw new AssertionError("A disabled button cannot be clicked: " + MessageFixture.customId(button));
            }
        }

        private static void requireOn(FakeMessage message, String customId) {
            if (!message.customIds().contains(customId)) {
                throw new AssertionError("The component '" + customId + "' is not on message " + message.id()
                        + " (any more): it shows " + message.customIds());
            }
        }

        private FakeMessage locate(String customId, String what) {
            List<FakeMessage> candidates = discord.knownMessages().stream()
                    .filter(message -> !message.isDeleted() && message.customIds().contains(customId))
                    .toList();
            if (candidates.size() != 1) {
                throw new AssertionError("Expected the " + what + " '" + customId + "' on exactly one message the bot posted, found it on "
                        + candidates.size() + ": " + candidates + ". Pass the message explicitly when several carry the same component.");
            }
            return candidates.getFirst();
        }

        FakeDiscord discord() {
            return discord;
        }

        FakeUser user() {
            return user;
        }

        FakeChannel channel() {
            return channel;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Slash commands
    // ---------------------------------------------------------------------------------------------

    public static final class SlashBuilder {
        private final UserInChannel actor;
        private final String name;
        private final List<ApplicationCommandInteractionOptionData> topLevel = new ArrayList<>();
        private String subcommand;
        private List<ApplicationCommandInteractionOptionData> subOptions;

        private SlashBuilder(UserInChannel actor, String name) {
            this.actor = actor;
            this.name = name;
        }

        /** Chooses the subcommand ({@code /poll repost}); options added afterwards belong to it. */
        public SlashBuilder sub(String subcommandName) {
            finishSub();
            this.subcommand = subcommandName;
            this.subOptions = new ArrayList<>();
            return this;
        }

        public SlashBuilder option(String optionName, String value) {
            return add(optionName, 3, value);
        }

        public SlashBuilder option(String optionName, boolean value) {
            return add(optionName, 5, Boolean.toString(value));
        }

        public SlashBuilder option(String optionName, long value) {
            return add(optionName, 4, Long.toString(value));
        }

        /** A role option; {@code roleId} is what Discord sends, the role need not exist unless the bot resolves it. */
        public SlashBuilder roleOption(String optionName, String roleId) {
            return add(optionName, 8, roleId);
        }

        public SlashBuilder channelOption(String optionName, FakeChannel option) {
            return add(optionName, 7, option.id());
        }

        public SlashBuilder userOption(String optionName, FakeUser option) {
            return add(optionName, 6, option.id());
        }

        private SlashBuilder add(String optionName, int type, String value) {
            ApplicationCommandInteractionOptionData data = ApplicationCommandInteractionOptionData.builder()
                    .name(optionName).type(type).value(value).build();
            (subOptions != null ? subOptions : topLevel).add(data);
            return this;
        }

        private void finishSub() {
            if (subcommand != null) {
                topLevel.add(ApplicationCommandInteractionOptionData.builder()
                        .name(subcommand).type(1).options(subOptions).build());
                subcommand = null;
                subOptions = null;
            }
        }

        /** Sends the command and waits until the bot's handler has finished. */
        public InteractionHandle emit() {
            InteractionHandle handle = emitWithoutWaiting();
            handle.handler().awaitCompletion();
            return handle;
        }

        public InteractionHandle emitWithoutWaiting() {
            finishSub();
            String interactionId = actor.discord().nextSnowflake();
            ApplicationCommandInteractionData data = ApplicationCommandInteractionData.builder()
                    .id(actor.discord().nextSnowflake())
                    .name(name)
                    .type(CHAT_INPUT)
                    .options(topLevel.isEmpty() ? Possible.absent() : Possible.of(topLevel))
                    .build();
            String description = "/" + name + (topLevel.stream().anyMatch(option -> option.type() == 1)
                    ? " " + topLevel.stream().filter(option -> option.type() == 1).findFirst().orElseThrow().name() : "")
                    + " by user " + actor.user().id() + " in channel " + actor.channel().id();
            InteractionHandle handle = actor.discord().register(
                    new InteractionHandle(actor.discord(), interactionId, description, actor.user(), actor.channel(), null));
            Interaction interaction = interaction(actor, interactionId, APPLICATION_COMMAND, data, null);
            ChatInputInteractionEvent event = new SlashEvent(actor.discord().client(), interaction, handle);
            handle.attach(actor.discord().emit(ChatInputInteractionEvent.class, event, description));
            return handle;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Button clicks and select menus
    // ---------------------------------------------------------------------------------------------

    public static final class ComponentBuilder {
        enum Kind { BUTTON, SELECT }

        private final UserInChannel actor;
        private final FakeMessage message;
        private final Kind kind;
        private final String customId;
        private final List<String> values;
        private final String forgedReason;

        private ComponentBuilder(UserInChannel actor, FakeMessage message, Kind kind, String customId, List<String> values, String forgedReason) {
            this.actor = actor;
            this.message = message;
            this.kind = kind;
            this.customId = customId;
            this.values = values;
            this.forgedReason = forgedReason;
        }

        public InteractionHandle emit() {
            InteractionHandle handle = emitWithoutWaiting();
            handle.handler().awaitCompletion();
            return handle;
        }

        public InteractionHandle emitWithoutWaiting() {
            if (message != null && message.isDeleted()) {
                throw new AssertionError("The message " + message.id() + " was deleted; a user cannot use its components");
            }
            String interactionId = actor.discord().nextSnowflake();
            ImmutableApplicationCommandInteractionData.Builder data = ApplicationCommandInteractionData.builder()
                    .customId(customId)
                    .componentType(kind == Kind.BUTTON ? BUTTON : STRING_SELECT);
            if (kind == Kind.SELECT) {
                data.values(values);
            }
            String description = (kind == Kind.BUTTON ? "click on " : "selection " + values + " in ") + customId
                    + " by user " + actor.user().id() + " in channel " + actor.channel().id()
                    + (forgedReason != null ? " (forged: " + forgedReason + ")" : "");
            InteractionHandle handle = actor.discord().register(
                    new InteractionHandle(actor.discord(), interactionId, description, actor.user(), actor.channel(), message));
            Interaction interaction = interaction(actor, interactionId, MESSAGE_COMPONENT, data.build(), message);
            FakeDiscord.Tracker tracker;
            if (kind == Kind.BUTTON) {
                tracker = actor.discord().emit(ButtonInteractionEvent.class, new ButtonEvent(actor.discord().client(), interaction, handle), description);
            } else {
                tracker = actor.discord().emit(SelectMenuInteractionEvent.class, new SelectEvent(actor.discord().client(), interaction, handle), description);
            }
            handle.attach(tracker);
            return handle;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Message context-menu commands
    // ---------------------------------------------------------------------------------------------

    public static final class MessageCommandBuilder {
        private final UserInChannel actor;
        private final String commandName;
        private final FakeMessage target;

        private MessageCommandBuilder(UserInChannel actor, String commandName, FakeMessage target) {
            this.actor = actor;
            this.commandName = commandName;
            this.target = target;
        }

        public InteractionHandle emit() {
            InteractionHandle handle = emitWithoutWaiting();
            handle.handler().awaitCompletion();
            return handle;
        }

        public InteractionHandle emitWithoutWaiting() {
            String interactionId = actor.discord().nextSnowflake();
            ApplicationCommandInteractionData data = ApplicationCommandInteractionData.builder()
                    .id(actor.discord().nextSnowflake())
                    .name(commandName)
                    .type(MESSAGE_CONTEXT_COMMAND)
                    .targetId(target.id())
                    .resolved(ApplicationCommandInteractionResolvedData.builder()
                            .messages(Map.of(target.id(), target.toMessageData()))
                            .build())
                    .build();
            String description = "message command '" + commandName + "' on message " + target.id()
                    + " by user " + actor.user().id() + " in channel " + actor.channel().id();
            InteractionHandle handle = actor.discord().register(
                    new InteractionHandle(actor.discord(), interactionId, description, actor.user(), actor.channel(), null));
            Interaction interaction = interaction(actor, interactionId, APPLICATION_COMMAND, data, null);
            handle.attach(actor.discord().emit(MessageInteractionEvent.class,
                    new MessageCommandEvent(actor.discord().client(), interaction, handle), description));
            return handle;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Interaction data
    // ---------------------------------------------------------------------------------------------

    /** Interaction data as Discord sends it, wrapped in an Interaction whose member answers permission questions from the fake. */
    private static Interaction interaction(UserInChannel actor, String interactionId, int type,
                                           ApplicationCommandInteractionData commandData, FakeMessage source) {
        FakeDiscord discord = actor.discord();
        FakeChannel channel = actor.channel();
        ImmutableInteractionData.Builder builder = discord4j.discordjson.json.InteractionData.builder()
                .id(Id.of(interactionId))
                .applicationId(Id.of(FakeDiscord.BOT_USER_ID))
                .type(type)
                .data(commandData)
                .channelId(Id.of(channel.id()))
                .token("token-" + interactionId)
                .version(1);
        Supplier<Optional<Member>> member;
        if (channel.kind() == FakeChannel.Kind.DIRECT_MESSAGE) {
            builder.user(actor.user().toUserData());
            member = Optional::empty;
        } else {
            FakeMember guildMember = channel.guild().member(actor.user().id());
            builder.guildId(Id.of(channel.guild().id())).member(guildMember.toMemberData());
            member = () -> Optional.of(guildMember.toMember());
        }
        if (source != null) {
            builder.message(source.toMessageData());
        }
        return new FakeInteraction(discord.client(), builder.build(), member);
    }

    /** A real {@link Interaction}; only the member differs, because real members compute permissions from the guild's role cache. */
    private static final class FakeInteraction extends Interaction {
        private final Supplier<Optional<Member>> member;

        FakeInteraction(GatewayDiscordClient gateway, discord4j.discordjson.json.InteractionData data, Supplier<Optional<Member>> member) {
            super(gateway, data);
            this.member = member;
        }

        @Override
        public Optional<Member> getMember() {
            return member.get();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Events: real Discord4J events whose terminal calls land in the handle
    // ---------------------------------------------------------------------------------------------

    private static final ShardInfo SHARD = ShardInfo.create(0, 1);

    private static final class SlashEvent extends ChatInputInteractionEvent {
        private final InteractionHandle handle;

        SlashEvent(GatewayDiscordClient gateway, Interaction interaction, InteractionHandle handle) {
            super(gateway, SHARD, interaction);
            this.handle = handle;
        }

        @Override
        public Mono<Void> reply(InteractionApplicationCommandCallbackSpec spec) {
            return handle.reply(spec);
        }

        @Override
        public Mono<Void> deferReply(InteractionCallbackSpec spec) {
            return handle.deferReply(spec);
        }

        @Override
        public Mono<Message> editReply(InteractionReplyEditSpec spec) {
            return handle.editReply(spec);
        }

        @Override
        public Mono<Void> deleteReply() {
            return handle.deleteReply();
        }

        @Override
        public Mono<Message> createFollowup(InteractionFollowupCreateSpec spec) {
            return handle.createFollowup(spec);
        }

        @Override
        protected Mono<Void> createInteractionResponse(InteractionResponseType type, InteractionApplicationCommandCallbackData data) {
            return Mono.error(handle.unmodelled("createInteractionResponse(" + type + ")"));
        }

        @Override
        protected Mono<Void> createInteractionResponse(InteractionResponseType type, MultipartRequest<InteractionApplicationCommandCallbackData> data) {
            return Mono.error(handle.unmodelled("createInteractionResponse(" + type + ")"));
        }
    }

    private static final class MessageCommandEvent extends MessageInteractionEvent {
        private final InteractionHandle handle;

        MessageCommandEvent(GatewayDiscordClient gateway, Interaction interaction, InteractionHandle handle) {
            super(gateway, SHARD, interaction);
            this.handle = handle;
        }

        @Override
        public Mono<Void> reply(InteractionApplicationCommandCallbackSpec spec) {
            return handle.reply(spec);
        }

        @Override
        public Mono<Void> deferReply(InteractionCallbackSpec spec) {
            return handle.deferReply(spec);
        }

        @Override
        public Mono<Message> editReply(InteractionReplyEditSpec spec) {
            return handle.editReply(spec);
        }

        @Override
        public Mono<Void> deleteReply() {
            return handle.deleteReply();
        }

        @Override
        public Mono<Message> createFollowup(InteractionFollowupCreateSpec spec) {
            return handle.createFollowup(spec);
        }

        @Override
        protected Mono<Void> createInteractionResponse(InteractionResponseType type, InteractionApplicationCommandCallbackData data) {
            return Mono.error(handle.unmodelled("createInteractionResponse(" + type + ")"));
        }

        @Override
        protected Mono<Void> createInteractionResponse(InteractionResponseType type, MultipartRequest<InteractionApplicationCommandCallbackData> data) {
            return Mono.error(handle.unmodelled("createInteractionResponse(" + type + ")"));
        }
    }

    private static final class ButtonEvent extends ButtonInteractionEvent {
        private final InteractionHandle handle;

        ButtonEvent(GatewayDiscordClient gateway, Interaction interaction, InteractionHandle handle) {
            super(gateway, SHARD, interaction);
            this.handle = handle;
        }

        @Override
        public Mono<Void> reply(InteractionApplicationCommandCallbackSpec spec) {
            return handle.reply(spec);
        }

        @Override
        public Mono<Void> deferReply(InteractionCallbackSpec spec) {
            return handle.deferReply(spec);
        }

        @Override
        public Mono<Void> edit(InteractionApplicationCommandCallbackSpec spec) {
            return handle.edit(spec);
        }

        @Override
        public Mono<Void> deferEdit(InteractionCallbackSpec spec) {
            return handle.deferEdit(spec);
        }

        @Override
        public Mono<Message> editReply(InteractionReplyEditSpec spec) {
            return handle.editReply(spec);
        }

        @Override
        public Mono<Void> deleteReply() {
            return handle.deleteReply();
        }

        @Override
        public Mono<Message> createFollowup(InteractionFollowupCreateSpec spec) {
            return handle.createFollowup(spec);
        }

        @Override
        protected Mono<Void> createInteractionResponse(InteractionResponseType type, InteractionApplicationCommandCallbackData data) {
            return Mono.error(handle.unmodelled("createInteractionResponse(" + type + ")"));
        }

        @Override
        protected Mono<Void> createInteractionResponse(InteractionResponseType type, MultipartRequest<InteractionApplicationCommandCallbackData> data) {
            return Mono.error(handle.unmodelled("createInteractionResponse(" + type + ")"));
        }
    }

    private static final class SelectEvent extends SelectMenuInteractionEvent {
        private final InteractionHandle handle;

        SelectEvent(GatewayDiscordClient gateway, Interaction interaction, InteractionHandle handle) {
            super(gateway, SHARD, interaction);
            this.handle = handle;
        }

        @Override
        public Mono<Void> reply(InteractionApplicationCommandCallbackSpec spec) {
            return handle.reply(spec);
        }

        @Override
        public Mono<Void> deferReply(InteractionCallbackSpec spec) {
            return handle.deferReply(spec);
        }

        @Override
        public Mono<Void> edit(InteractionApplicationCommandCallbackSpec spec) {
            return handle.edit(spec);
        }

        @Override
        public Mono<Void> deferEdit(InteractionCallbackSpec spec) {
            return handle.deferEdit(spec);
        }

        @Override
        public Mono<Message> editReply(InteractionReplyEditSpec spec) {
            return handle.editReply(spec);
        }

        @Override
        public Mono<Void> deleteReply() {
            return handle.deleteReply();
        }

        @Override
        public Mono<Message> createFollowup(InteractionFollowupCreateSpec spec) {
            return handle.createFollowup(spec);
        }

        @Override
        protected Mono<Void> createInteractionResponse(InteractionResponseType type, InteractionApplicationCommandCallbackData data) {
            return Mono.error(handle.unmodelled("createInteractionResponse(" + type + ")"));
        }

        @Override
        protected Mono<Void> createInteractionResponse(InteractionResponseType type, MultipartRequest<InteractionApplicationCommandCallbackData> data) {
            return Mono.error(handle.unmodelled("createInteractionResponse(" + type + ")"));
        }
    }

    /** Reads what the interaction builders need from components. */
    private static final class MessageFixture {
        private MessageFixture() {
        }

        static String customId(MessageComponent component) {
            return component instanceof Button button
                    ? button.getData().customId().toOptional().orElseThrow(() -> new AssertionError("A link button cannot be clicked"))
                    : ((SelectMenu) component).getCustomId();
        }
    }
}
