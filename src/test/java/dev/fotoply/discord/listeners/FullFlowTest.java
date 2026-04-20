package dev.fotoply.discord.listeners;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.GlobalCommandRegistrar;
import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.listeners.slash.ConfigCommandHandler;
import dev.fotoply.discord.listeners.slash.PollCommandHandler;
import dev.fotoply.discord.listeners.slash.RemindCommandHandler;
import dev.fotoply.discord.listeners.slash.SlashCommandHandler;
import dev.fotoply.discord.listeners.slash.WhenCommandHandler;
import dev.fotoply.discord.service.ConfigService;
import dev.fotoply.discord.service.PermissionService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.PollUpdateBatchService;
import dev.fotoply.discord.service.ReadyNotificationService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import dev.fotoply.discord.store.SessionStore;
import dev.fotoply.discord.util.DateUtil;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.event.domain.interaction.MessageInteractionEvent;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.event.domain.lifecycle.ReadyEvent;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.Button;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.command.ApplicationCommandInteractionOptionValue;
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.Role;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.spec.InteractionApplicationCommandCallbackReplyMono;
import discord4j.core.spec.InteractionCallbackSpecDeferEditMono;
import discord4j.core.spec.InteractionReplyEditMono;
import discord4j.core.spec.MessageCreateMono;
import discord4j.core.spec.MessageEditMono;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(5)
class FullFlowTest {

    private PollStore pollStore;
    private ReminderService reminderService;
    private ReadyNotificationService readyNotificationService;
    private GatewayDiscordClient client;
    private PollAttachmentService attachmentService;
    private Path tempDbPath;

    @BeforeEach
    void setUp() throws Exception {
        tempDbPath = Files.createTempFile("when-flow-test", ".db");
        System.setProperty("WHEN_DB_PATH", tempDbPath.toString());
        pollStore = new PollStore(new ObjectMapper().findAndRegisterModules());
        client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        reminderService = new ReminderService(client, pollStore);
        readyNotificationService = new ReadyNotificationService(pollStore, reminderService, client);
        attachmentService = spy(new PollAttachmentService());
    }

    @AfterEach
    void tearDown() throws Exception {
        readyNotificationService.stop();
        pollStore.close();
        System.clearProperty("WHEN_DB_PATH");
        Files.deleteIfExists(tempDbPath);
        Files.deleteIfExists(tempDbPath.resolveSibling(tempDbPath.getFileName() + "-wal"));
        Files.deleteIfExists(tempDbPath.resolveSibling(tempDbPath.getFileName() + "-shm"));
    }

    @Test
    void buttonClose_closeAction_whenRequesterIsNotCreatorAndNotAdmin_repliesWithAuthorizationError() throws Exception {
        Poll poll = pollStore.createPoll("channel-1", "creator-1", List.of("2026-04-19"), null);
        ButtonInteractionEvent event = SlashCommandListenerFixtures.closeButtonEvent(poll.getId(), "user-x", PermissionSet.none());
        SlashCommandListener listener = newListener();

        listener.handleButton(event).subscribe();

        verify(event.reply().withEphemeral(true)).withContent("Only poll creator or admin can close this poll.");
    }

    @Test
    void buttonClose_closeAction_whenAdminClosesPoll_cancelsPendingReadyAndAttemptsRefresh() throws Exception {
        PermissionSet admin = PermissionSet.of(Permission.ADMINISTRATOR);
        Poll poll = pollStore.createPoll("channel-1", "creator-1", List.of("2026-04-19"), null);
        ButtonInteractionEvent event = SlashCommandListenerFixtures.closeButtonEvent(poll.getId(), "admin-user", admin);
        SlashCommandListener listener = newListener();

        listener.handleButton(event).subscribe();

        assertThat(pollStore.findById(poll.getId())).isPresent();
        assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isTrue();
        verify(event).deferEdit();
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void highLevelWhenFlow_afterStartup_createsPollAndBuildsExpectedMessages() throws Exception {
        Sinks.Many<ReadyEvent> readyEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ChatInputInteractionEvent> slashEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<SelectMenuInteractionEvent> selectEvents = Sinks.many().multicast().onBackpressureBuffer();

        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);

        ReadyNotificationService flowReadyService = new ReadyNotificationService(pollStore, reminderService, client);
        when(client.getChannelById(any(Snowflake.class))).thenReturn(Mono.empty());

        when(client.on(eq(ReadyEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ReadyEvent, Publisher<?>> handler = invocation.getArgument(1);
            return readyEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(ChatInputInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ChatInputInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return slashEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(SelectMenuInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<SelectMenuInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return selectEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(ButtonInteractionEvent.class), any(Function.class))).thenReturn(Flux.empty());
        when(client.on(eq(MessageInteractionEvent.class), any(Function.class))).thenReturn(Flux.empty());

        SessionStore flowSessionStore = new SessionStore();
        ConfigService configService = new ConfigService(pollStore);
        PollService pollService = new PollService(pollStore, flowSessionStore, configService, flowReadyService);
        PollInteractionHandler pollInteractionHandler = new PollInteractionHandler(
                pollService,
                new PermissionService(),
                mock(PollUpdateBatchService.class)
        );
        WhenSelectInteractionHandler whenSelectInteractionHandler = new WhenSelectInteractionHandler(pollService, attachmentService);
        PollReconciliationHandler pollReconciliationHandler = new PollReconciliationHandler(pollService);
        List<SlashCommandHandler> slashHandlers = List.of(new WhenCommandHandler(pollService));

        SlashCommandListener flowListener = new SlashCommandListener(
                client,
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                slashHandlers,
                true
        );
        assertThat(flowListener).isNotNull();

        readyEvents.tryEmitNext(readyEvent);
        assertThat(pollStore.openPolls()).isEmpty();

        String userId = "flow-user";
        String roleId = "777";
        String channelId = "9001";
        List<String> upcoming = pollService.listUpcomingUtcDates(5);
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(1);

        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.of(Snowflake.of(roleId)));

        slashEvents.tryEmitNext(slashWhen);

        ArgumentCaptor<List> setupComponentsCaptor = ArgumentCaptor.forClass(List.class);
        verify(slashWhen.reply().withEphemeral(true).withContent("Select a date range"), timeout(1000))
                .withComponents(setupComponentsCaptor.capture());

        List<ActionRow> setupRows = (List<ActionRow>) (List<?>) setupComponentsCaptor.getValue();
        assertThat(setupRows).hasSize(2);
        assertThat((SelectMenu) setupRows.getFirst().getChildren().getFirst()).extracting(SelectMenu::getCustomId)
                .isEqualTo(InteractionIds.WHEN_FIRST);
        assertThat((SelectMenu) setupRows.get(1).getChildren().getFirst()).extracting(SelectMenu::isDisabled)
                .isEqualTo(true);

        SelectMenuInteractionEvent firstSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelect.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(firstSelect.getValues()).thenReturn(List.of(firstDate));

        selectEvents.tryEmitNext(firstSelect);

        ArgumentCaptor<List> firstSelectComponentsCaptor = ArgumentCaptor.forClass(List.class);
        verify(firstSelect.edit().withContent("Select a date range"), timeout(1000))
                .withComponents(firstSelectComponentsCaptor.capture());
        List<ActionRow> firstSelectRows = (List<ActionRow>) (List<?>) firstSelectComponentsCaptor.getValue();
        SelectMenu lastDateMenu = (SelectMenu) firstSelectRows.get(1).getChildren().getFirst();
        assertThat(lastDateMenu.isDisabled()).isFalse();
        assertThat(lastDateMenu.getOptions()).extracting(SelectMenu.Option::getValue).contains(lastDate);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono createMono = mock(MessageCreateMono.class);

        when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of(lastDate));
        when(lastSelect.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(lastSelect.deleteReply()).thenReturn(Mono.empty());
        when(lastSelect.getInteraction().getGuildId()).thenReturn(Optional.empty());
        when(lastSelect.getInteraction().getChannel()).thenReturn(Mono.just(channel));

        when(channel.getId()).thenReturn(Snowflake.of(channelId));
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);

        selectEvents.tryEmitNext(lastSelect);

        ArgumentCaptor<String> pollContentCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List> pollComponentsCaptor = ArgumentCaptor.forClass(List.class);
        verify(channel, timeout(1000)).createMessage(pollContentCaptor.capture());
        verify(createMono, timeout(1000)).withComponents(pollComponentsCaptor.capture());

        assertThat(pollContentCaptor.getValue())
                .startsWith("<@&" + roleId + ">\nPoll\n")
                .contains("Votes: (none)");

        List<ActionRow> pollRows = new ArrayList<>((List<ActionRow>) (List<?>) pollComponentsCaptor.getValue());
        assertThat(pollRows).hasSize(2);
        assertThat(((Button) pollRows.getFirst().getChildren().getFirst()).getCustomId())
                .startsWith(InteractionIds.TOGGLE_PREFIX)
                .endsWith(":" + firstDate);
        assertThat(((Button) pollRows.get(1).getChildren().getFirst()).getCustomId())
                .startsWith(InteractionIds.TOGGLE_ALL_PREFIX);

        flowReadyService.stop();

    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void highLevelWhenFlow_withoutRoleOption_createsPollWithoutRoleMentionPrefix() {
        Sinks.Many<ReadyEvent> readyEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ChatInputInteractionEvent> slashEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<SelectMenuInteractionEvent> selectEvents = Sinks.many().multicast().onBackpressureBuffer();

        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);

        ReadyNotificationService flowReadyService = new ReadyNotificationService(pollStore, reminderService, client);
        when(client.getChannelById(any(Snowflake.class))).thenReturn(Mono.empty());

        when(client.on(eq(ReadyEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ReadyEvent, Publisher<?>> handler = invocation.getArgument(1);
            return readyEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(ChatInputInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ChatInputInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return slashEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(SelectMenuInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<SelectMenuInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return selectEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(ButtonInteractionEvent.class), any(Function.class))).thenReturn(Flux.empty());
        when(client.on(eq(MessageInteractionEvent.class), any(Function.class))).thenReturn(Flux.empty());

        SessionStore flowSessionStore = new SessionStore();
        ConfigService configService = new ConfigService(pollStore);
        PollService pollService = new PollService(pollStore, flowSessionStore, configService, flowReadyService);
        PollInteractionHandler pollInteractionHandler = new PollInteractionHandler(
                pollService,
                new PermissionService(),
                mock(PollUpdateBatchService.class)
        );
        WhenSelectInteractionHandler whenSelectInteractionHandler = new WhenSelectInteractionHandler(pollService, attachmentService);
        PollReconciliationHandler pollReconciliationHandler = new PollReconciliationHandler(pollService);
        List<SlashCommandHandler> slashHandlers = List.of(new WhenCommandHandler(pollService));

        SlashCommandListener flowListener = new SlashCommandListener(
                client,
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                slashHandlers,
                true
        );
        assertThat(flowListener).isNotNull();

        readyEvents.tryEmitNext(readyEvent);

        String userId = "flow-user-no-role";
        String channelId = "9002";
        List<String> upcoming = pollService.listUpcomingUtcDates(5);
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(1);

        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.empty());

        slashEvents.tryEmitNext(slashWhen);

        SelectMenuInteractionEvent firstSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelect.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(firstSelect.getValues()).thenReturn(List.of(firstDate));
        selectEvents.tryEmitNext(firstSelect);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono createMono = mock(MessageCreateMono.class);

        when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of(lastDate));
        when(lastSelect.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(lastSelect.deleteReply()).thenReturn(Mono.empty());
        when(lastSelect.getInteraction().getGuildId()).thenReturn(Optional.empty());
        when(lastSelect.getInteraction().getChannel()).thenReturn(Mono.just(channel));

        when(channel.getId()).thenReturn(Snowflake.of(channelId));
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);

        selectEvents.tryEmitNext(lastSelect);

        ArgumentCaptor<String> pollContentCaptor = ArgumentCaptor.forClass(String.class);
        verify(channel, timeout(1000)).createMessage(pollContentCaptor.capture());

        assertThat(pollContentCaptor.getValue())
                .startsWith("Poll\n")
                .doesNotContain("<@&")
                .contains("Votes: (none)");

        flowReadyService.stop();
    }

    @Test
    void pollList_afterTwoPollsCreated_rendersNewestFirst() throws Exception {
        FlowRuntime runtime = newRuntime(client);

        Poll older = createPollThroughWhenFlow(runtime, "poll-list-user-old", "91001", "2026-05-01", "2026-05-02");
        Thread.sleep(2);
        Poll newer = createPollThroughWhenFlow(runtime, "poll-list-user-new", "91002", "2026-05-03", "2026-05-04");

        ChatInputInteractionEvent event = pollListEvent();
        runtime.slashEvents().tryEmitNext(event);

        ArgumentCaptor<String> replyCaptor = ArgumentCaptor.forClass(String.class);
        verify(event.reply().withEphemeral(true), timeout(1000)).withContent(replyCaptor.capture());
        String content = replyCaptor.getValue();

        assertThat(content).startsWith("Open polls:\n");
        assertThat(content).contains("#" + newer.getId() + " in <#91002>");
        assertThat(content).contains("#" + older.getId() + " in <#91001>");
        assertThat(content.indexOf(newer.getId())).isLessThan(content.indexOf(older.getId()));

        runtime.readyService().stop();
    }

    @Test
    void pollList_whenNoOpenPolls_returnsEmptyStateMessage() {
        FlowRuntime runtime = newRuntime(client);

        ChatInputInteractionEvent event = pollListEvent();
        runtime.slashEvents().tryEmitNext(event);

        ArgumentCaptor<String> replyCaptor = ArgumentCaptor.forClass(String.class);
        verify(event.reply().withEphemeral(true), timeout(1000)).withContent(replyCaptor.capture());
        assertThat(replyCaptor.getValue()).isEqualTo("No open polls.");

        runtime.readyService().stop();
        runtime.pollUpdateBatchService().stop();
    }

    @Test
    void configDefaultRole_setShowAndClear_persistsAcrossSlashFlow() {
        FlowRuntime runtime = newRuntimeWithConfig(client);

        ChatInputInteractionEvent setEvent = configDefaultRoleEvent("set", "8888", "config-user", "92011");
        runtime.slashEvents().tryEmitNext(setEvent);
        verify(setEvent.reply().withEphemeral(true), timeout(1000)).withContent("Default role set to <@&8888>.");
        assertThat(pollStore.getChannelConfig("99101", "92011", ChannelConfigKeys.DEFAULT_ROLE)).contains("8888");

        ChatInputInteractionEvent showEvent = configDefaultRoleEvent(null, null, "config-user", "92011");
        runtime.slashEvents().tryEmitNext(showEvent);
        verify(showEvent.reply().withEphemeral(true), timeout(1000)).withContent("Default role: <@&8888>");

        ChatInputInteractionEvent clearEvent = configDefaultRoleEvent("clear", null, "config-user", "92011");
        runtime.slashEvents().tryEmitNext(clearEvent);
        verify(clearEvent.reply().withEphemeral(true), timeout(1000)).withContent("Default role cleared.");
        assertThat(pollStore.getChannelConfig("99101", "92011", ChannelConfigKeys.DEFAULT_ROLE)).isEmpty();

        ChatInputInteractionEvent showAfterClearEvent = configDefaultRoleEvent(null, null, "config-user", "92011");
        runtime.slashEvents().tryEmitNext(showAfterClearEvent);
        verify(showAfterClearEvent.reply().withEphemeral(true), timeout(1000)).withContent("Default role is not set.");

        runtime.readyService().stop();
    }

    @Test
    void configReminders_setAndShow_persistsEnabledIntervalAndStartTime() {
        FlowRuntime runtime = newRuntimeWithConfig(client);

        ChatInputInteractionEvent setEvent = configRemindersEvent("set", false, 12L, "08:00", "config-user", "92012");
        runtime.slashEvents().tryEmitNext(setEvent);
        verify(setEvent.reply().withEphemeral(true), timeout(1000)).withContent("Reminders config updated.");
        assertThat(pollStore.getChannelConfig("99102", "92012", ChannelConfigKeys.REMINDERS_ENABLED)).contains("false");
        assertThat(pollStore.getChannelConfig("99102", "92012", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).contains("12");
        assertThat(pollStore.getChannelConfig("99102", "92012", ChannelConfigKeys.REMINDERS_START_TIME)).contains("08:00");

        ChatInputInteractionEvent showEvent = configRemindersEvent(null, null, null, null, "config-user", "92012");
        runtime.slashEvents().tryEmitNext(showEvent);
        verify(showEvent.reply().withEphemeral(true), timeout(1000)).withContent(
                "Reminders config:\n- enabled: false\n- intervalHours: 12\n- startTime: 08:00"
        );

        runtime.readyService().stop();
    }

    @Test
    void configReady_setAndShow_persistsDelayParsingAndEnabledFlag() {
        FlowRuntime runtime = newRuntimeWithConfig(client);

        ChatInputInteractionEvent setEvent = configReadyEvent("set", true, "5m", "config-user", "92013");
        runtime.slashEvents().tryEmitNext(setEvent);
        verify(setEvent.reply().withEphemeral(true), timeout(1000)).withContent("Ready config updated.");
        assertThat(pollStore.getChannelConfig("99103", "92013", ChannelConfigKeys.READY_ENABLED)).contains("true");
        assertThat(pollStore.getChannelConfig("99103", "92013", ChannelConfigKeys.READY_DELAY_MS)).contains("300000");

        ChatInputInteractionEvent showEvent = configReadyEvent(null, null, null, "config-user", "92013");
        runtime.slashEvents().tryEmitNext(showEvent);
        verify(showEvent.reply().withEphemeral(true), timeout(1000)).withContent(
                "Ready config:\n- enabled: true\n- delayMs: 300000"
        );

        runtime.readyService().stop();
    }

    @Test
    void pollRepost_whenDestinationProvided_repostsPollAndDeletesOldMessage() throws Exception {
        FlowRuntime runtime = newRuntime(client);

        String sourceChannelId = "93021";
        String destinationChannelId = "93022";
        String oldMessageId = "93023";
        String newMessageId = "93024";
        String creatorId = "poll-repost-creator";
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, sourceChannelId, "2026-10-21", "2026-10-22", oldMessageId);

        MessageChannel oldChannel = mock(MessageChannel.class);
        Message oldMessage = mock(Message.class);
        MessageChannel destinationChannel = mock(MessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono(newMessageId);
        when(oldMessage.delete()).thenReturn(Mono.empty());
        when(oldChannel.getMessageById(Snowflake.of(oldMessageId))).thenReturn(Mono.just(oldMessage));
        when(client.getChannelById(Snowflake.of(sourceChannelId)).ofType(MessageChannel.class)).thenReturn(Mono.just(oldChannel));
        when(destinationChannel.getId()).thenReturn(Snowflake.of(destinationChannelId));
        when(destinationChannel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);
        when(client.getChannelById(Snowflake.of(destinationChannelId)).ofType(MessageChannel.class)).thenReturn(Mono.just(destinationChannel));

        ChatInputInteractionEvent repostEvent = pollRepostEvent(client, poll.getId(), destinationChannelId, creatorId, sourceChannelId, destinationChannel);
        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent.reply().withEphemeral(true), timeout(1000)).withContent("Poll reposted.");
        awaitPollLinkedToMessage(newMessageId);

        assertThat(pollStore.findByMessageId(newMessageId)).isPresent();
        Poll reposted = pollStore.findByMessageId(newMessageId).orElseThrow();
        assertThat(reposted.getChannelId()).isEqualTo(destinationChannelId);
        assertThat(reposted.getMessageId()).isEqualTo(newMessageId);

        verify(oldMessage, timeout(1000)).delete();

        runtime.readyService().stop();
    }

    @Test
    void reopenPoll_contextMenu_whenClosed_reopensAndRefreshesMessage() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        FlowRuntime runtime = null;
        try {
            doReturn(Mono.just(Optional.empty())).when(attachmentService).buildGridImageFile(any(), any(), any());

                runtime = newRuntimeWithRefresh(client);

            String channelId = "93101";
            String creatorId = "creator-reopen";
            Poll poll = createPollThroughWhenFlow(runtime, creatorId, channelId, "2026-09-21", "2026-09-22", "93102");

            GuildMessageChannel guildChannel = mock(GuildMessageChannel.class);
            Message message = mock(Message.class);
            MessageEditMono editMono = mock(MessageEditMono.class);
            when(client.getChannelById(Snowflake.of(channelId)).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(guildChannel));
            when(guildChannel.getMessageById(any())).thenReturn(Mono.just(message));
            when(guildChannel.getGuild()).thenReturn(Mono.empty());
            when(message.edit()).thenReturn(editMono);
            when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
            when(editMono.withComponents(anyList())).thenReturn(editMono);
            when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
            when(editMono.then()).thenReturn(Mono.empty());

            ButtonInteractionEvent closeEvent = SlashCommandListenerFixtures.closeButtonEvent(poll.getId(), creatorId, PermissionSet.none());
            InteractionCallbackSpecDeferEditMono closeDeferMono = mock(InteractionCallbackSpecDeferEditMono.class);
            when(closeEvent.deferEdit()).thenReturn(closeDeferMono);
            when(closeDeferMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));

            runtime.buttonEvents().tryEmitNext(closeEvent);
            assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isTrue();

            MessageInteractionEvent reopenEvent = reopenPollEvent("93102", "admin-reopen");
            runtime.messageEvents().tryEmitNext(reopenEvent);

            verify(reopenEvent.reply().withEphemeral(true), timeout(1000)).withContent(anyString());
            awaitPollClosedState(poll.getId(), false);
        } finally {
            if (runtime != null) {
                runtime.readyService().stop();
                runtime.pollUpdateBatchService().stop();
            }
            if (previousDelay == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previousDelay);
            }
        }
    }

    private Poll createPollThroughWhenFlow(FlowRuntime runtime,
                                           String userId,
                                           String channelId,
                                           String firstDate,
                                           String lastDate) throws Exception {
        return createPollThroughWhenFlow(runtime, userId, channelId, firstDate, lastDate, null);
    }

    private Poll createPollThroughWhenFlow(FlowRuntime runtime,
                                           String userId,
                                           String channelId,
                                           String firstDate,
                                           String lastDate,
                                           String messageId) throws Exception {
        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        runtime.slashEvents().tryEmitNext(slashWhen);

        SelectMenuInteractionEvent firstSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelect.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(firstSelect.getValues()).thenReturn(List.of(firstDate));
        runtime.selectEvents().tryEmitNext(firstSelect);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        String postedMessageId = messageId != null
                ? messageId
                : String.valueOf(Integer.toUnsignedLong(Objects.hash(userId, channelId, firstDate, lastDate)));
        MessageCreateMono createMono = completedMessageCreateMono(postedMessageId);

        when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of(lastDate));
        when(lastSelect.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(lastSelect.deleteReply()).thenReturn(Mono.empty());
        when(lastSelect.getInteraction().getGuildId()).thenReturn(Optional.empty());
        when(lastSelect.getInteraction().getChannel()).thenReturn(Mono.just(channel));
        when(channel.getId()).thenReturn(Snowflake.of(channelId));
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);
        if (messageId != null) {
            Message created = mock(Message.class, RETURNS_DEEP_STUBS);
            when(created.getId()).thenReturn(Snowflake.of(messageId));
            //noinspection unchecked
            when(createMono.flatMap(any(Function.class))).thenAnswer(invocation -> {
                Function<Message, Publisher<?>> mapper = invocation.getArgument(0);
                return Mono.from(mapper.apply(created));
            });
        }

        runtime.selectEvents().tryEmitNext(lastSelect);
        verify(channel, timeout(1000)).createMessage(anyString());
        awaitPollLinkedToMessage(postedMessageId);

        return pollStore.openPolls().stream()
                .filter(poll -> channelId.equals(poll.getChannelId()))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void whenFlow_reversedLastDate_repliesWithValidationError() {
        FlowRuntime runtime = newRuntime(client);

        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn("u-invalid-range");
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        runtime.slashEvents().tryEmitNext(slashWhen);

        SelectMenuInteractionEvent firstSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelect.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelect.getInteraction().getUser().getId().asString()).thenReturn("u-invalid-range");
        when(firstSelect.getValues()).thenReturn(List.of("2026-06-10"));
        runtime.selectEvents().tryEmitNext(firstSelect);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn("u-invalid-range");
        when(lastSelect.getValues()).thenReturn(List.of("2026-06-09"));
        runtime.selectEvents().tryEmitNext(lastSelect);

        verify(lastSelect.reply().withEphemeral(true), timeout(1000)).withContent("Last date must be on or after first date.");
        runtime.readyService().stop();
    }

    @Test
    void pollVoting_threePeopleAcrossFiveDays_starsOnlyDaysWithAllVoters() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        PollUpdateBatchService pollUpdateBatchService = null;
        try {
            Sinks.Many<ButtonInteractionEvent> buttonEvents = Sinks.many().multicast().onBackpressureBuffer();
            when(client.on(eq(ReadyEvent.class), any(Function.class))).thenReturn(Flux.empty());
            when(client.on(eq(ChatInputInteractionEvent.class), any(Function.class))).thenReturn(Flux.empty());
            when(client.on(eq(SelectMenuInteractionEvent.class), any(Function.class))).thenReturn(Flux.empty());
            when(client.on(eq(ButtonInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
                Function<ButtonInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
                return buttonEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
            });
            when(client.on(eq(MessageInteractionEvent.class), any(Function.class))).thenReturn(Flux.empty());

            SessionStore flowSessionStore = new SessionStore();
            ConfigService configService = new ConfigService(pollStore);
                ReadyNotificationService flowReadyService = new ReadyNotificationService(pollStore, reminderService, client);
            PollService pollService = new PollService(pollStore, flowSessionStore, configService, flowReadyService);
            pollUpdateBatchService = new PollUpdateBatchService(pollService, pollStore, new PollAttachmentService(), client);

            PollInteractionHandler pollInteractionHandler = new PollInteractionHandler(
                    pollService,
                    new PermissionService(),
                    pollUpdateBatchService
            );
            SlashCommandListener listener = new SlashCommandListener(
                    client,
                    pollInteractionHandler,
                    new WhenSelectInteractionHandler(pollService, new PollAttachmentService()),
                    new PollReconciliationHandler(pollService),
                    List.of(),
                    true
            );
            assertThat(listener).isNotNull();

            String channelId = "92001";
            String messageId = "92002";
            List<String> dates = List.of("2026-07-01", "2026-07-02", "2026-07-03", "2026-07-04", "2026-07-05");
            Poll poll = pollStore.createPoll(channelId, "creator", dates, null);
            pollStore.setMessageAndChannel(poll.getId(), channelId, messageId);

            GuildMessageChannel guildChannel = mock(GuildMessageChannel.class);
            Message message = mock(Message.class);
            MessageEditMono editMono = mock(MessageEditMono.class);
            when(client.getChannelById(Snowflake.of(channelId)).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(guildChannel));
            when(guildChannel.getMessageById(Snowflake.of(messageId))).thenReturn(Mono.just(message));
            when(guildChannel.getMembers()).thenReturn(Flux.empty());
            when(guildChannel.getGuild()).thenReturn(Mono.empty());
            when(message.edit()).thenReturn(editMono);
            when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
            when(editMono.withComponents(anyList())).thenReturn(editMono);
            when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
            when(editMono.then()).thenReturn(Mono.empty());

            buttonEvents.tryEmitNext(voteEvent(poll.getId(), dates.get(0), "1001"));
            buttonEvents.tryEmitNext(voteEvent(poll.getId(), dates.get(1), "1001"));
            buttonEvents.tryEmitNext(voteEvent(poll.getId(), dates.get(3), "1001"));
            buttonEvents.tryEmitNext(voteEvent(poll.getId(), dates.get(0), "1002"));
            buttonEvents.tryEmitNext(voteEvent(poll.getId(), dates.get(1), "1002"));
            buttonEvents.tryEmitNext(voteEvent(poll.getId(), dates.get(2), "1002"));
            buttonEvents.tryEmitNext(voteEvent(poll.getId(), dates.get(0), "1003"));
            buttonEvents.tryEmitNext(voteEvent(poll.getId(), dates.get(2), "1003"));
            buttonEvents.tryEmitNext(voteEvent(poll.getId(), dates.get(3), "1003"));
            buttonEvents.tryEmitNext(voteEvent(poll.getId(), dates.get(4), "1003"));

            ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
            verify(editMono, timeout(1500).atLeastOnce()).withContentOrNull(contentCaptor.capture());
            String rendered = contentCaptor.getAllValues().getLast();

            assertThat(rendered.split("⭐ ", -1).length - 1).isEqualTo(1);
            assertThat(rendered).contains("⭐ " + DateUtil.dayMonthLabel(dates.getFirst()));
            assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(1)));
            assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(2)));
            assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(3)));
            assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(4)));

            flowReadyService.stop();
        } finally {
            if (pollUpdateBatchService != null) {
                pollUpdateBatchService.stop();
            }
            if (previousDelay == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previousDelay);
            }
        }
    }

    @Test
    void pollControls_toggleAll_thenSelectingNoneClearsRealDatesAndRefreshesMessage() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        FlowRuntime runtime = null;
        try {
            doReturn(Mono.just(Optional.empty())).when(attachmentService).buildGridImageFile(any(), any(), any());

                runtime = newRuntimeWithRefresh(client);

            String channelId = "93001";
            String userId = "vote-user";
            List<String> dates = List.of("2026-09-01", "2026-09-02", "2026-09-03");
            Poll poll = createPollThroughWhenFlow(runtime, "creator", channelId, dates.getFirst(), dates.getLast(), "93002");

            GuildMessageChannel guildChannel = mock(GuildMessageChannel.class);
            Message message = mock(Message.class);
            MessageEditMono editMono = mock(MessageEditMono.class);
            when(client.getChannelById(Snowflake.of(channelId)).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(guildChannel));
            when(guildChannel.getMessageById(any())).thenReturn(Mono.just(message));
            when(guildChannel.getGuild()).thenReturn(Mono.empty());
            when(message.edit()).thenReturn(editMono);
            when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
            when(editMono.withComponents(anyList())).thenReturn(editMono);
            when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
            when(editMono.then()).thenReturn(Mono.empty());

            runtime.buttonEvents().tryEmitNext(toggleAllEvent(poll.getId(), userId));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), Poll.NONE, userId));
            for (String date : dates) {
                assertThat(pollStore.findById(poll.getId()).orElseThrow().getSelections().getOrDefault(date, Set.of())).doesNotContain(userId);
            }
            assertThat(pollStore.findById(poll.getId()).orElseThrow().getSelections().getOrDefault(Poll.NONE, Set.of())).contains(userId);

        } finally {
            if (runtime != null) {
                runtime.readyService().stop();
                runtime.pollUpdateBatchService().stop();
            }
            if (previousDelay == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previousDelay);
            }
        }
    }

    @Test
    void pollControls_closePoll_thenLaterVotesAreRejected() throws Exception {
        FlowRuntime runtime = null;
        try {
            doReturn(Mono.just(Optional.empty())).when(attachmentService).buildGridImageFile(any(), any(), any());

                runtime = newRuntimeWithRefresh(client);

            String channelId = "93011";
            String creatorId = "creator-close";
            String voterId = "late-voter";
            List<String> dates = List.of("2026-09-11", "2026-09-12");
            Poll poll = createPollThroughWhenFlow(runtime, creatorId, channelId, dates.getFirst(), dates.get(1), "93012");

            ButtonInteractionEvent closeEvent = SlashCommandListenerFixtures.closeButtonEvent(poll.getId(), creatorId, PermissionSet.none());
            InteractionCallbackSpecDeferEditMono closeDeferMono = mock(InteractionCallbackSpecDeferEditMono.class);
            when(closeEvent.deferEdit()).thenReturn(closeDeferMono);
            when(closeDeferMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));

            runtime.buttonEvents().tryEmitNext(closeEvent);

            assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isTrue();

            ButtonInteractionEvent rejectedVote = voteEvent(poll.getId(), dates.getFirst(), voterId);
            InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
            when(rejectedVote.reply()).thenReturn(replyMono);
            when(replyMono.withEphemeral(true)).thenReturn(replyMono);
            when(replyMono.withContent(anyString())).thenReturn(replyMono);

            runtime.buttonEvents().tryEmitNext(rejectedVote);

            verify(replyMono, timeout(1000)).withContent("Vote rejected. Poll may be closed or date invalid.");

        } finally {
            if (runtime != null) {
                runtime.readyService().stop();
                runtime.pollUpdateBatchService().stop();
            }
        }
    }

    @Test
    void remindNow_unscopedPoll_mentionsOnlyMissingChannelMember() throws Exception {
        FlowRuntime runtime = newRuntime(client);

        Poll poll = pollStore.createPoll("90101", "creator", List.of("2026-08-01"), null);
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), "2026-08-01", "10101"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), "2026-08-01", "10102"));

        GuildMessageChannel pollChannel = mock(GuildMessageChannel.class);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);
        Member voter1 = member("10101", Set.of("30101"));
        Member voter2 = member("10102", Set.of("30101"));
        Member missing = member("10103", Set.of("30101"));
        when(client.getChannelById(Snowflake.of("90101")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(pollChannel));
        when(pollChannel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId().asString()).thenReturn("70101");
        when(pollChannel.getMembers()).thenReturn(Flux.just(voter1, voter2, missing));

        ArgumentCaptor<String> remindCaptor = ArgumentCaptor.forClass(String.class);
        MessageCreateMono remindCreateMono = completedMessageCreateMono("8001");
        when(pollChannel.createMessage(remindCaptor.capture())).thenReturn(remindCreateMono);

        ChatInputInteractionEvent remindNow = remindNowEvent("90101", "admin", "70101");
        runtime.slashEvents().tryEmitNext(remindNow);

        assertThat(remindCaptor.getValue()).contains("<@10103>");
        assertThat(remindCaptor.getValue()).doesNotContain("<@10101>").doesNotContain("<@10102>");

        runtime.readyService().stop();
    }

    @Test
    void remindNow_roleScopedPoll_ignoresMembersWithoutRole() throws Exception {
        FlowRuntime runtime = newRuntime(client);

        Poll poll = pollStore.createPoll("90102", "creator", List.of("2026-08-02"), Set.of("30201"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), "2026-08-02", "10201"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), "2026-08-02", "10202"));

        GuildMessageChannel pollChannel = mock(GuildMessageChannel.class);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);
        Member r1 = member("10201", Set.of("30201"));
        Member r2 = member("10202", Set.of("30201"));
        Member missingRoleTarget = member("10203", Set.of("30201"));
        Member noRole = member("10204", Set.of());
        when(client.getChannelById(Snowflake.of("90102")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(pollChannel));
        when(pollChannel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId().asString()).thenReturn("70102");
        when(pollChannel.getMembers()).thenReturn(Flux.just(r1, r2, missingRoleTarget, noRole));

        ArgumentCaptor<String> remindCaptor = ArgumentCaptor.forClass(String.class);
        MessageCreateMono remindCreateMono = completedMessageCreateMono("8002");
        when(pollChannel.createMessage(remindCaptor.capture())).thenReturn(remindCreateMono);

        ChatInputInteractionEvent remindNow = remindNowEvent("90102", "admin", "70102");
        runtime.slashEvents().tryEmitNext(remindNow);

        assertThat(remindCaptor.getValue()).contains("<@10203>");
        assertThat(remindCaptor.getValue()).doesNotContain("<@10204>");

        runtime.readyService().stop();
    }

    @Test
    void remindNow_unscopedPoll_ignoresPeopleOutsidePollChannel() throws Exception {
        FlowRuntime runtime = newRuntime(client);

        Poll poll = pollStore.createPoll("90103", "creator", List.of("2026-08-03"), null);
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), "2026-08-03", "10301"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), "2026-08-03", "10302"));

        GuildMessageChannel pollChannel = mock(GuildMessageChannel.class);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);
        Member c1 = member("10301", Set.of());
        Member c2 = member("10302", Set.of());
        Member missingInPollChannel = member("10303", Set.of());
        Member outsiderOtherChannel = member("10399", Set.of());
        when(client.getChannelById(Snowflake.of("90103")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(pollChannel));
        when(pollChannel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId().asString()).thenReturn("70103");
        when(pollChannel.getMembers()).thenReturn(Flux.just(c1, c2, missingInPollChannel));
        // Represents users present elsewhere in the guild but not in this poll channel.
        when(client.getChannelById(Snowflake.of("90200")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(mock(GuildMessageChannel.class)));
        assertThat(outsiderOtherChannel.getId().asString()).isEqualTo("10399");

        ArgumentCaptor<String> remindCaptor = ArgumentCaptor.forClass(String.class);
        MessageCreateMono remindCreateMono = completedMessageCreateMono("8003");
        when(pollChannel.createMessage(remindCaptor.capture())).thenReturn(remindCreateMono);

        ChatInputInteractionEvent remindNow = remindNowEvent("90103", "admin", "70103");
        runtime.slashEvents().tryEmitNext(remindNow);

        assertThat(remindCaptor.getValue()).contains("<@10303>");
        assertThat(remindCaptor.getValue()).doesNotContain("<@10399>");

        runtime.readyService().stop();
    }

    @Test
    void pollViewToggle_openPoll_switchesContentBetweenListAndGridAndBackAgain() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        FlowRuntime runtime = null;
        try {
            doReturn(Mono.just(Optional.empty())).when(attachmentService).buildGridImageFile(any(), any(), any());

                runtime = newRuntimeWithRefresh(client);

            String channelId = "94001";
            String userId = "view-user";
            Poll poll = createPollThroughWhenFlow(runtime, userId, channelId, "2026-10-01", "2026-10-03", "94002");

            GuildMessageChannel guildChannel = mock(GuildMessageChannel.class);
            Message message = mock(Message.class);
            MessageEditMono editMono = mock(MessageEditMono.class);
            when(client.getChannelById(Snowflake.of(channelId)).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(guildChannel));
            when(guildChannel.getMessageById(Snowflake.of(poll.getMessageId()))).thenReturn(Mono.just(message));
            when(guildChannel.getGuild()).thenReturn(Mono.empty());
            when(message.edit()).thenReturn(editMono);
            when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
            when(editMono.withComponents(anyList())).thenReturn(editMono);
            when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
            when(editMono.then()).thenReturn(Mono.empty());

            runtime.buttonEvents().tryEmitNext(viewToggleEvent(poll.getId(), userId));
            awaitPollViewMode(poll.getId(), Poll.ViewMode.GRID);

            runtime.buttonEvents().tryEmitNext(viewToggleEvent(poll.getId(), userId));
            awaitPollViewMode(poll.getId(), Poll.ViewMode.LIST);

            ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
            verify(editMono, timeout(1500).atLeast(2)).withContentOrNull(contentCaptor.capture());
            List<String> contents = contentCaptor.getAllValues();
            assertThat(contents).isNotEmpty();
            assertThat(contents.getFirst()).contains("Poll (grid view)");
            assertThat(contents.getLast()).contains("Poll\n").doesNotContain("Poll (grid view)");

        } finally {
            if (runtime != null) {
                runtime.readyService().stop();
                runtime.pollUpdateBatchService().stop();
            }
            if (previousDelay == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previousDelay);
            }
        }
    }

    @Test
    void pollViewToggle_whenPollIsClosed_returnsExplicitError() throws Exception {
        FlowRuntime runtime = null;
        try {
            doReturn(Mono.just(Optional.empty())).when(attachmentService).buildGridImageFile(any(), any(), any());

                runtime = newRuntimeWithRefresh(client);

            String channelId = "94011";
            String creatorId = "view-creator";
            Poll poll = createPollThroughWhenFlow(runtime, creatorId, channelId, "2026-10-11", "2026-10-12", "94012");

            ButtonInteractionEvent closeEvent = SlashCommandListenerFixtures.closeButtonEvent(poll.getId(), creatorId, PermissionSet.none());
            InteractionCallbackSpecDeferEditMono closeDeferMono = mock(InteractionCallbackSpecDeferEditMono.class);
            when(closeEvent.deferEdit()).thenReturn(closeDeferMono);
            when(closeDeferMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));

            runtime.buttonEvents().tryEmitNext(closeEvent);
            awaitPollClosedState(poll.getId(), true);

            ButtonInteractionEvent viewToggle = viewToggleEvent(poll.getId(), "view-user-closed");
            InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
            when(viewToggle.reply()).thenReturn(replyMono);
            when(replyMono.withEphemeral(true)).thenReturn(replyMono);
            when(replyMono.withContent(anyString())).thenReturn(replyMono);

            runtime.buttonEvents().tryEmitNext(viewToggle);

            verify(replyMono, timeout(1000)).withContent("Cannot toggle view for this poll.");
        } finally {
            if (runtime != null) {
                runtime.readyService().stop();
                runtime.pollUpdateBatchService().stop();
            }
        }
    }

    private FlowRuntime newRuntime(GatewayDiscordClient ignoredClient) {
        return newRuntime(ignoredClient, mock(PollUpdateBatchService.class));
    }

    private FlowRuntime newRuntime(GatewayDiscordClient ignoredClient,
                                   PollUpdateBatchService pollUpdateBatchService) {
        Sinks.Many<ReadyEvent> readyEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ChatInputInteractionEvent> slashEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<SelectMenuInteractionEvent> selectEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ButtonInteractionEvent> buttonEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<MessageInteractionEvent> messageEvents = Sinks.many().multicast().onBackpressureBuffer();

        ReadyNotificationService flowReadyService = new ReadyNotificationService(pollStore, reminderService, client);
        SessionStore flowSessionStore = new SessionStore();
        ConfigService configService = new ConfigService(pollStore);
        PollService pollService = new PollService(pollStore, flowSessionStore, configService, flowReadyService);

        when(client.on(eq(ReadyEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ReadyEvent, Publisher<?>> handler = invocation.getArgument(1);
            return readyEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(ChatInputInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ChatInputInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return slashEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(SelectMenuInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<SelectMenuInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return selectEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(ButtonInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ButtonInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return buttonEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(MessageInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<MessageInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return messageEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });

        PollInteractionHandler pollInteractionHandler = new PollInteractionHandler(
                pollService,
                new PermissionService(),
                pollUpdateBatchService
        );
        WhenSelectInteractionHandler whenSelectInteractionHandler = new WhenSelectInteractionHandler(pollService, attachmentService);
        PollReconciliationHandler pollReconciliationHandler = new PollReconciliationHandler(pollService);

        List<SlashCommandHandler> slashHandlers = new ArrayList<>();
        slashHandlers.add(new WhenCommandHandler(pollService));
        slashHandlers.add(new PollCommandHandler(pollService, attachmentService));
        slashHandlers.add(new RemindCommandHandler(reminderService, new PermissionService()));

        SlashCommandListener listener = new SlashCommandListener(
                client,
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                slashHandlers,
                true
        );
        assertThat(listener).isNotNull();
        return new FlowRuntime(readyEvents, slashEvents, selectEvents, buttonEvents, messageEvents, flowReadyService, pollUpdateBatchService);
    }

    private FlowRuntime newRuntimeWithConfig(GatewayDiscordClient ignoredClient) {
        Sinks.Many<ReadyEvent> readyEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ChatInputInteractionEvent> slashEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<SelectMenuInteractionEvent> selectEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ButtonInteractionEvent> buttonEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<MessageInteractionEvent> messageEvents = Sinks.many().multicast().onBackpressureBuffer();

        ReadyNotificationService flowReadyService = new ReadyNotificationService(pollStore, reminderService, client);
        SessionStore flowSessionStore = new SessionStore();
        ConfigService configService = new ConfigService(pollStore);
        PollService pollService = new PollService(pollStore, flowSessionStore, configService, flowReadyService);

        when(client.on(eq(ReadyEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ReadyEvent, Publisher<?>> handler = invocation.getArgument(1);
            return readyEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(ChatInputInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ChatInputInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return slashEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(SelectMenuInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<SelectMenuInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return selectEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(ButtonInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ButtonInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return buttonEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(MessageInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<MessageInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return messageEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });

        PollUpdateBatchService pollUpdateBatchService = mock(PollUpdateBatchService.class);

        PollInteractionHandler pollInteractionHandler = new PollInteractionHandler(
                pollService,
                new PermissionService(),
                pollUpdateBatchService
        );
        WhenSelectInteractionHandler whenSelectInteractionHandler = new WhenSelectInteractionHandler(pollService, attachmentService);
        PollReconciliationHandler pollReconciliationHandler = new PollReconciliationHandler(pollService);

        List<SlashCommandHandler> slashHandlers = new ArrayList<>();
        slashHandlers.add(new ConfigCommandHandler(configService, new PermissionService(), mock(GlobalCommandRegistrar.class)));
        slashHandlers.add(new WhenCommandHandler(pollService));
        slashHandlers.add(new PollCommandHandler(pollService, attachmentService));
        slashHandlers.add(new RemindCommandHandler(reminderService, new PermissionService()));

        SlashCommandListener listener = new SlashCommandListener(
                client,
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                slashHandlers,
                true
        );
        assertThat(listener).isNotNull();
        return new FlowRuntime(readyEvents, slashEvents, selectEvents, buttonEvents, messageEvents, flowReadyService, pollUpdateBatchService);
    }

    private FlowRuntime newRuntimeWithRefresh(GatewayDiscordClient ignoredClient) {
        Sinks.Many<ReadyEvent> readyEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ChatInputInteractionEvent> slashEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<SelectMenuInteractionEvent> selectEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ButtonInteractionEvent> buttonEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<MessageInteractionEvent> messageEvents = Sinks.many().multicast().onBackpressureBuffer();

        ReadyNotificationService flowReadyService = new ReadyNotificationService(pollStore, reminderService, client);
        SessionStore flowSessionStore = new SessionStore();
        ConfigService configService = new ConfigService(pollStore);
        PollService pollService = new PollService(pollStore, flowSessionStore, configService, flowReadyService);

        when(client.on(eq(ReadyEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ReadyEvent, Publisher<?>> handler = invocation.getArgument(1);
            return readyEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(ChatInputInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ChatInputInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return slashEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(SelectMenuInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<SelectMenuInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return selectEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(ButtonInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ButtonInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return buttonEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(MessageInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<MessageInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return messageEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });

        PollUpdateBatchService pollUpdateBatchService = new PollUpdateBatchService(pollService, pollStore, attachmentService, client);

        PollInteractionHandler pollInteractionHandler = new PollInteractionHandler(
                pollService,
                new PermissionService(),
                pollUpdateBatchService
        );
        WhenSelectInteractionHandler whenSelectInteractionHandler = new WhenSelectInteractionHandler(pollService, attachmentService);
        PollReconciliationHandler pollReconciliationHandler = new PollReconciliationHandler(pollService);

        List<SlashCommandHandler> slashHandlers = new ArrayList<>();
        slashHandlers.add(new WhenCommandHandler(pollService));
        slashHandlers.add(new PollCommandHandler(pollService, attachmentService));
        slashHandlers.add(new RemindCommandHandler(reminderService, new PermissionService()));

        SlashCommandListener listener = new SlashCommandListener(
                client,
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                slashHandlers,
                true
        );
        assertThat(listener).isNotNull();
        return new FlowRuntime(readyEvents, slashEvents, selectEvents, buttonEvents, messageEvents, flowReadyService, pollUpdateBatchService);
    }

    private static ChatInputInteractionEvent pollListEvent() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        when(event.getCommandName()).thenReturn("poll");
        when(sub.getName()).thenReturn("list");
        when(event.getOptions()).thenReturn(List.of(sub));
        return event;
    }

    private static ChatInputInteractionEvent configDefaultRoleEvent(String action, String roleId, String userId, String channelId) {
        ApplicationCommandInteractionOption defaultRole = mock(ApplicationCommandInteractionOption.class);
        when(defaultRole.getName()).thenReturn("default-role");
        if (action == null) {
            when(defaultRole.getOption("action")).thenReturn(Optional.empty());
        } else {
            ApplicationCommandInteractionOption actionOption = stringOption(action);
            when(defaultRole.getOption("action")).thenReturn(Optional.of(actionOption));
        }
        if (roleId == null) {
            when(defaultRole.getOption("role")).thenReturn(Optional.empty());
        } else {
            ApplicationCommandInteractionOption roleOption = roleOption(roleId);
            when(defaultRole.getOption("role")).thenReturn(Optional.of(roleOption));
        }
        return configEvent("config", defaultRole, userId, channelId, "99101");
    }

    private static ChatInputInteractionEvent configRemindersEvent(String action,
                                                                   Boolean enabled,
                                                                   Long intervalHours,
                                                                   String startTime,
                                                                   String userId,
                                                                   String channelId) {
        ApplicationCommandInteractionOption reminders = mock(ApplicationCommandInteractionOption.class);
        when(reminders.getName()).thenReturn("reminders");
        if (action == null) {
            when(reminders.getOption("action")).thenReturn(Optional.empty());
        } else {
            ApplicationCommandInteractionOption actionOption = stringOption(action);
            when(reminders.getOption("action")).thenReturn(Optional.of(actionOption));
        }
        if (enabled == null) {
            when(reminders.getOption("enabled")).thenReturn(Optional.empty());
        } else {
            ApplicationCommandInteractionOption enabledOption = booleanOption(enabled);
            when(reminders.getOption("enabled")).thenReturn(Optional.of(enabledOption));
        }
        if (intervalHours == null) {
            when(reminders.getOption("interval_hours")).thenReturn(Optional.empty());
        } else {
            ApplicationCommandInteractionOption intervalOption = longOption(intervalHours);
            when(reminders.getOption("interval_hours")).thenReturn(Optional.of(intervalOption));
        }
        if (startTime == null) {
            when(reminders.getOption("start_time")).thenReturn(Optional.empty());
        } else {
            ApplicationCommandInteractionOption startTimeOption = stringOption(startTime);
            when(reminders.getOption("start_time")).thenReturn(Optional.of(startTimeOption));
        }
        return configEvent("config", reminders, userId, channelId, "99102");
    }

    private static ChatInputInteractionEvent configReadyEvent(String action,
                                                               Boolean enabled,
                                                               String delay,
                                                               String userId,
                                                               String channelId) {
        ApplicationCommandInteractionOption ready = mock(ApplicationCommandInteractionOption.class);
        when(ready.getName()).thenReturn("ready");
        if (action == null) {
            when(ready.getOption("action")).thenReturn(Optional.empty());
        } else {
            ApplicationCommandInteractionOption actionOption = stringOption(action);
            when(ready.getOption("action")).thenReturn(Optional.of(actionOption));
        }
        if (enabled == null) {
            when(ready.getOption("enabled")).thenReturn(Optional.empty());
        } else {
            ApplicationCommandInteractionOption enabledOption = booleanOption(enabled);
            when(ready.getOption("enabled")).thenReturn(Optional.of(enabledOption));
        }
        if (delay == null) {
            when(ready.getOption("delay")).thenReturn(Optional.empty());
        } else {
            ApplicationCommandInteractionOption delayOption = stringOption(delay);
            when(ready.getOption("delay")).thenReturn(Optional.of(delayOption));
        }
        return configEvent("config", ready, userId, channelId, "99103");
    }

    private static ChatInputInteractionEvent pollRepostEvent(GatewayDiscordClient client,
                                                             String pollId,
                                                             String destinationChannelId,
                                                             String userId,
                                                             String channelId,
                                                             MessageChannel destination) {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption idOption = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption channelOption = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue idValue = mock(ApplicationCommandInteractionOptionValue.class);
        ApplicationCommandInteractionOptionValue channelValue = mock(ApplicationCommandInteractionOptionValue.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);

        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(sub.getName()).thenReturn("repost");
        when(sub.getOption("id")).thenReturn(Optional.of(idOption));
        when(idOption.getValue()).thenReturn(Optional.of(idValue));
        when(idValue.asString()).thenReturn(pollId);
        when(sub.getOption("channel")).thenReturn(Optional.of(channelOption));
        when(channelOption.getValue()).thenReturn(Optional.of(channelValue));
        when(channelValue.asChannel().ofType(MessageChannel.class)).thenReturn(Mono.just(destination));
        when(destination.getId()).thenReturn(Snowflake.of(destinationChannelId));
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of(channelId));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("99301")));
        when(event.getClient()).thenReturn(client);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        return event;
    }

    private static ChatInputInteractionEvent configEvent(String commandName,
                                                         ApplicationCommandInteractionOption subcommand,
                                                         String userId,
                                                         String channelId,
                                                         String guildId) {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);
        when(event.getCommandName()).thenReturn(commandName);
        when(event.getOptions()).thenReturn(List.of(subcommand));
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of(channelId));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of(guildId)));
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        return event;
    }

    private static ChatInputInteractionEvent remindNowEvent(String channelId, String userId, String guildId) {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        Member member = mock(Member.class);

        when(sub.getName()).thenReturn("now");
        when(event.getCommandName()).thenReturn("remind");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of(channelId));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of(guildId)));
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        when(event.deferReply().withEphemeral(true).then(ArgumentMatchers.<Mono<Integer>>any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(event.editReply(anyString())).thenReturn(mock(InteractionReplyEditMono.class));
        return event;
    }

    private static ApplicationCommandInteractionOption stringOption(String value) {
        ApplicationCommandInteractionOption option = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue optionValue = mock(ApplicationCommandInteractionOptionValue.class);
        when(option.getValue()).thenReturn(Optional.of(optionValue));
        when(optionValue.asString()).thenReturn(value);
        return option;
    }

    private static ApplicationCommandInteractionOption booleanOption(boolean value) {
        ApplicationCommandInteractionOption option = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue optionValue = mock(ApplicationCommandInteractionOptionValue.class);
        when(option.getValue()).thenReturn(Optional.of(optionValue));
        when(optionValue.asBoolean()).thenReturn(value);
        return option;
    }

    private static ApplicationCommandInteractionOption longOption(long value) {
        ApplicationCommandInteractionOption option = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue optionValue = mock(ApplicationCommandInteractionOptionValue.class);
        when(option.getValue()).thenReturn(Optional.of(optionValue));
        when(optionValue.asLong()).thenReturn(value);
        return option;
    }

    private static ApplicationCommandInteractionOption roleOption(String roleId) {
        ApplicationCommandInteractionOption option = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue optionValue = mock(ApplicationCommandInteractionOptionValue.class);
        Role role = mock(Role.class);
        when(role.getId()).thenReturn(Snowflake.of(roleId));
        when(option.getValue()).thenReturn(Optional.of(optionValue));
        when(optionValue.asRole()).thenReturn(Mono.just(role));
        return option;
    }

    private static ButtonInteractionEvent voteEvent(String pollId, String date, String userId) {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionCallbackSpecDeferEditMono defer = mock(InteractionCallbackSpecDeferEditMono.class);
        when(event.getCustomId()).thenReturn(InteractionIds.TOGGLE_PREFIX + pollId + ":" + date);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.deferEdit()).thenReturn(defer);
        return event;
    }

    private static ButtonInteractionEvent toggleAllEvent(String pollId, String userId) {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionCallbackSpecDeferEditMono defer = mock(InteractionCallbackSpecDeferEditMono.class);
        when(event.getCustomId()).thenReturn(InteractionIds.TOGGLE_ALL_PREFIX + pollId);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.deferEdit()).thenReturn(defer);
        return event;
    }

    private static ButtonInteractionEvent viewToggleEvent(String pollId, String userId) {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionCallbackSpecDeferEditMono defer = mock(InteractionCallbackSpecDeferEditMono.class);
        when(event.getCustomId()).thenReturn(InteractionIds.VIEW_PREFIX + pollId);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.deferEdit()).thenReturn(defer);
        when(defer.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        return event;
    }

    private static MessageInteractionEvent reopenPollEvent(String messageId, String userId) {
        MessageInteractionEvent event = mock(MessageInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        Member member = mock(Member.class);
        Message message = mock(Message.class);

        doAnswer(invocation -> {
            CoreSubscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(replyMono).subscribe((CoreSubscriber<? super Void>) any());

        when(event.getCommandName()).thenReturn("Reopen poll");
        when(event.getResolvedMessage()).thenReturn(message);
        when(message.getId()).thenReturn(Snowflake.of(messageId));
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        when(event.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        return event;
    }

    private static Member member(String id, Set<String> roleIds) {
        Member member = mock(Member.class);
        LinkedHashSet<Snowflake> snowflakeRoles = new LinkedHashSet<>();
        roleIds.forEach(role -> snowflakeRoles.add(Snowflake.of(role)));
        when(member.getId()).thenReturn(Snowflake.of(id));
        when(member.isBot()).thenReturn(false);
        when(member.getRoleIds()).thenReturn(snowflakeRoles);
        return member;
    }

    private void awaitPollClosedState(String pollId, boolean expectedClosed) throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            boolean currentClosed = pollStore.findById(pollId)
                    .map(Poll::isClosed)
                    .orElseThrow();
            if (currentClosed == expectedClosed) {
                return;
            }
            Thread.sleep(50);
        }

        assertThat(pollStore.findById(pollId).orElseThrow().isClosed()).isEqualTo(expectedClosed);
    }

    private void awaitPollViewMode(String pollId, Poll.ViewMode expectedViewMode) throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            Poll.ViewMode currentViewMode = pollStore.findById(pollId)
                    .map(Poll::getViewMode)
                    .orElseThrow();
            if (currentViewMode == expectedViewMode) {
                return;
            }
            Thread.sleep(50);
        }

        assertThat(pollStore.findById(pollId).orElseThrow().getViewMode()).isEqualTo(expectedViewMode);
    }

    private void awaitPollLinkedToMessage(String messageId) throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            if (pollStore.findByMessageId(messageId).isPresent()) {
                return;
            }
            Thread.sleep(50);
        }

        assertThat(pollStore.findByMessageId(messageId)).isPresent();
    }

    @SuppressWarnings("unchecked")
    private static MessageCreateMono completedMessageCreateMono(String messageId) {
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        Message sent = mock(Message.class, RETURNS_DEEP_STUBS);
        when(sent.getId()).thenReturn(Snowflake.of(messageId));
        doAnswer(invocation -> {
            CoreSubscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onNext(sent);
            subscriber.onComplete();
            return null;
        }).when(createMono).subscribe((CoreSubscriber<? super Message>) any());
        doAnswer(invocation -> {
            Subscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onNext(sent);
            subscriber.onComplete();
            return null;
        }).when(createMono).subscribe((Subscriber<? super Message>) any());
        when(createMono.flatMap(any(Function.class))).thenAnswer(invocation -> {
            Function<Message, Publisher<?>> mapper = invocation.getArgument(0);
            return Mono.from(mapper.apply(sent));
        });
        return createMono;
    }

    private record FlowRuntime(
            Sinks.Many<ReadyEvent> readyEvents,
            Sinks.Many<ChatInputInteractionEvent> slashEvents,
            Sinks.Many<SelectMenuInteractionEvent> selectEvents,
            Sinks.Many<ButtonInteractionEvent> buttonEvents,
            Sinks.Many<MessageInteractionEvent> messageEvents,
            ReadyNotificationService readyService,
            PollUpdateBatchService pollUpdateBatchService
    ) {
    }

    private SlashCommandListener newListener() {
        return SlashCommandListenerTestFactory.create(
                pollStore,
                new SessionStore(),
                reminderService,
                readyNotificationService
        );
    }
}


