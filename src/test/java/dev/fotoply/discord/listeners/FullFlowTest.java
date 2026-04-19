package dev.fotoply.discord.listeners;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.InteractionIds;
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
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.object.entity.channel.GuildMessageChannel;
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
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(5)
class FullFlowTest {

    private PollStore pollStore;
    private GatewayDiscordClient reminderClient;
    private ReminderService reminderService;
    private ReadyNotificationService readyNotificationService;
    private Path tempDbPath;

    @BeforeEach
    void setUp() throws Exception {
        tempDbPath = Files.createTempFile("when-flow-test", ".db");
        System.setProperty("WHEN_DB_PATH", tempDbPath.toString());
        pollStore = new PollStore(new ObjectMapper().findAndRegisterModules());
        reminderClient = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        reminderService = new ReminderService(reminderClient, pollStore);
        readyNotificationService = new ReadyNotificationService(pollStore, reminderService, reminderClient);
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
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        Sinks.Many<ReadyEvent> readyEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ChatInputInteractionEvent> slashEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<SelectMenuInteractionEvent> selectEvents = Sinks.many().multicast().onBackpressureBuffer();

        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);

        ReminderService flowReminderService = new ReminderService(client, pollStore);
        ReadyNotificationService flowReadyService = new ReadyNotificationService(pollStore, flowReminderService, client);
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
        WhenSelectInteractionHandler whenSelectInteractionHandler = new WhenSelectInteractionHandler(pollService, new PollAttachmentService());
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
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        Sinks.Many<ReadyEvent> readyEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ChatInputInteractionEvent> slashEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<SelectMenuInteractionEvent> selectEvents = Sinks.many().multicast().onBackpressureBuffer();

        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);

        ReminderService flowReminderService = new ReminderService(client, pollStore);
        ReadyNotificationService flowReadyService = new ReadyNotificationService(pollStore, flowReminderService, client);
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
        WhenSelectInteractionHandler whenSelectInteractionHandler = new WhenSelectInteractionHandler(pollService, new PollAttachmentService());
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
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        ReminderService flowReminderService = new ReminderService(client, pollStore);
        FlowRuntime runtime = newRuntime(client, flowReminderService, true, true, false);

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

    private Poll createPollThroughWhenFlow(FlowRuntime runtime,
                                           String userId,
                                           String channelId,
                                           String firstDate,
                                           String lastDate) {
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

        runtime.selectEvents().tryEmitNext(lastSelect);
        verify(channel, timeout(1000)).createMessage(anyString());

        return pollStore.openPolls().stream()
                .filter(poll -> channelId.equals(poll.getChannelId()))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void whenFlow_reversedLastDate_repliesWithValidationError() {
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        ReminderService flowReminderService = new ReminderService(client, pollStore);
        FlowRuntime runtime = newRuntime(client, flowReminderService, true, false, false);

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
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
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
            ReminderService flowReminderService = new ReminderService(client, pollStore);
            ReadyNotificationService flowReadyService = new ReadyNotificationService(pollStore, flowReminderService, client);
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
    void remindNow_unscopedPoll_mentionsOnlyMissingChannelMember() throws Exception {
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        ReminderService flowReminderService = new ReminderService(client, pollStore);
        FlowRuntime runtime = newRuntime(client, flowReminderService, false, false, true);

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
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        ReminderService flowReminderService = new ReminderService(client, pollStore);
        FlowRuntime runtime = newRuntime(client, flowReminderService, false, false, true);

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
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        ReminderService flowReminderService = new ReminderService(client, pollStore);
        FlowRuntime runtime = newRuntime(client, flowReminderService, false, false, true);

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

    private FlowRuntime newRuntime(GatewayDiscordClient client,
                                   ReminderService flowReminderService,
                                   boolean includeWhen,
                                   boolean includePoll,
                                   boolean includeRemind) {
        Sinks.Many<ReadyEvent> readyEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ChatInputInteractionEvent> slashEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<SelectMenuInteractionEvent> selectEvents = Sinks.many().multicast().onBackpressureBuffer();
        Sinks.Many<ButtonInteractionEvent> buttonEvents = Sinks.many().multicast().onBackpressureBuffer();

        ReadyNotificationService flowReadyService = new ReadyNotificationService(pollStore, flowReminderService, client);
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
        when(client.on(eq(MessageInteractionEvent.class), any(Function.class))).thenReturn(Flux.empty());

        PollInteractionHandler pollInteractionHandler = new PollInteractionHandler(
                pollService,
                new PermissionService(),
                mock(PollUpdateBatchService.class)
        );
        WhenSelectInteractionHandler whenSelectInteractionHandler = new WhenSelectInteractionHandler(pollService, new PollAttachmentService());
        PollReconciliationHandler pollReconciliationHandler = new PollReconciliationHandler(pollService);

        List<SlashCommandHandler> slashHandlers = new ArrayList<>();
        if (includeWhen) {
            slashHandlers.add(new WhenCommandHandler(pollService));
        }
        if (includePoll) {
            slashHandlers.add(new PollCommandHandler(pollService, new PollAttachmentService()));
        }
        if (includeRemind) {
            slashHandlers.add(new RemindCommandHandler(flowReminderService, new PermissionService()));
        }

        SlashCommandListener listener = new SlashCommandListener(
                client,
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                slashHandlers,
                true
        );
        assertThat(listener).isNotNull();
        return new FlowRuntime(readyEvents, slashEvents, selectEvents, buttonEvents, flowReadyService);
    }

    private static ChatInputInteractionEvent pollListEvent() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        when(event.getCommandName()).thenReturn("poll");
        when(sub.getName()).thenReturn("list");
        when(event.getOptions()).thenReturn(List.of(sub));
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

    private static ButtonInteractionEvent voteEvent(String pollId, String date, String userId) {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionCallbackSpecDeferEditMono defer = mock(InteractionCallbackSpecDeferEditMono.class);
        when(event.getCustomId()).thenReturn(InteractionIds.TOGGLE_PREFIX + pollId + ":" + date);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.deferEdit()).thenReturn(defer);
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
        return createMono;
    }

    private record FlowRuntime(
            Sinks.Many<ReadyEvent> readyEvents,
            Sinks.Many<ChatInputInteractionEvent> slashEvents,
            Sinks.Many<SelectMenuInteractionEvent> selectEvents,
            Sinks.Many<ButtonInteractionEvent> buttonEvents,
            ReadyNotificationService readyService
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







