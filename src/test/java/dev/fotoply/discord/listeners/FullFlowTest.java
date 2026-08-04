package dev.fotoply.discord.listeners;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.GlobalCommandRegistrar;
import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PollService;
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
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.command.ApplicationCommandInteractionOptionValue;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.Button;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.entity.*;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.*;
import discord4j.rest.RestClient;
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
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.core.type.filter.AssignableTypeFilter;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.core.publisher.Sinks;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Timeout(5)
class FullFlowTest {

    private PollStore pollStore;
    private GatewayDiscordClient client;
    private PollAttachmentService attachmentService;
    private Path tempDbPath;
    private Sinks.Many<ReadyEvent> readyEvents;
    private Sinks.Many<ChatInputInteractionEvent> slashEvents;
    private Sinks.Many<SelectMenuInteractionEvent> selectEvents;
    private Sinks.Many<ButtonInteractionEvent> buttonEvents;
    private Sinks.Many<MessageInteractionEvent> messageEvents;

    @BeforeEach
    void setUp() throws Exception {
        tempDbPath = Files.createTempFile("when-flow-test", ".db");
        System.setProperty("WHEN_DB_PATH", tempDbPath.toString());
        pollStore = new PollStore(new ObjectMapper().findAndRegisterModules());
        client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        readyEvents = Sinks.many().multicast().onBackpressureBuffer();
        slashEvents = Sinks.many().multicast().onBackpressureBuffer();
        selectEvents = Sinks.many().multicast().onBackpressureBuffer();
        buttonEvents = Sinks.many().multicast().onBackpressureBuffer();
        messageEvents = Sinks.many().multicast().onBackpressureBuffer();
        wireFakeDiscordClient();
        attachmentService = spy(new PollAttachmentService());
    }

    @AfterEach
    void tearDown() throws Exception {
        pollStore.close();
        System.clearProperty("WHEN_DB_PATH");
        Files.deleteIfExists(tempDbPath);
        Files.deleteIfExists(tempDbPath.resolveSibling(tempDbPath.getFileName() + "-wal"));
        Files.deleteIfExists(tempDbPath.resolveSibling(tempDbPath.getFileName() + "-shm"));
    }

    private void wireFakeDiscordClient() {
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
        when(client.on(eq(ButtonInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<ButtonInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return buttonEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
        when(client.on(eq(MessageInteractionEvent.class), any(Function.class))).thenAnswer(invocation -> {
            Function<MessageInteractionEvent, Publisher<?>> handler = invocation.getArgument(1);
            return messageEvents.asFlux().flatMap(event -> Flux.from(handler.apply(event)));
        });
    }

    @Test
    void buttonClose_closeAction_whenRequesterIsNotCreatorAndNotAdmin_repliesWithAuthorizationError() throws Exception {
        Poll poll = pollStore.createPoll("channel-1", "creator-1", List.of("2026-04-19"), null);
        ButtonInteractionEvent event = closeButtonEvent(poll.getId(), "user-x", PermissionSet.none());
        FlowRuntime runtime = createRuntime();

        runtime.buttonEvents.tryEmitNext(event);

        verify(event.reply().withEphemeral(true)).withContent("Only poll creator or admin can close this poll.");
        assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isFalse();
        runtime.close();
    }

    @Test
    void buttonClose_closeAction_whenAdminClosesPoll_cancelsPendingReadyAndAttemptsRefresh() throws Exception {
        PermissionSet admin = PermissionSet.of(Permission.ADMINISTRATOR);
        Poll poll = pollStore.createPoll("channel-1", "creator-1", List.of("2026-04-19"), null);
        ButtonInteractionEvent event = closeButtonEvent(poll.getId(), "admin-user", admin);
        FlowRuntime runtime = createRuntime();

        runtime.buttonEvents.tryEmitNext(event);

        assertThat(pollStore.findById(poll.getId())).isPresent();
        assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isTrue();
        verify(event).deferEdit();
        runtime.close();
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void highLevelWhenFlow_afterStartup_createsPollAndBuildsExpectedMessages() {
        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);
        FlowRuntime runtime = createRuntime();

        runtime.readyEvents().tryEmitNext(readyEvent);
        assertThat(pollStore.openPolls()).isEmpty();

        String userId = "flow-user";
        String roleId = "777";
        String channelId = "9001";
        List<String> upcoming = runtime.pollService().listUpcomingUtcDates(5);
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(1);

        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.of(Snowflake.of(roleId)));

        runtime.slashEvents().tryEmitNext(slashWhen);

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

        runtime.selectEvents().tryEmitNext(firstSelect);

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

        runtime.selectEvents().tryEmitNext(lastSelect);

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

        Poll createdPoll = pollStore.openPolls().stream()
                .filter(p -> channelId.equals(p.getChannelId()))
                .findFirst()
                .orElseThrow();
        assertThat(createdPoll.getRoleIds()).containsExactly(roleId);
        assertThat(createdPoll.getRealDates()).contains(firstDate, lastDate);

        runtime.close();
    }

    @Test
    void highLevelWhenFlow_withoutRoleOption_createsPollWithoutRoleMentionPrefix() {
        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);
        FlowRuntime runtime = createRuntime();

        runtime.readyEvents().tryEmitNext(readyEvent);

        String userId = "flow-user-no-role";
        String channelId = "9002";
        List<String> upcoming = runtime.pollService().listUpcomingUtcDates(5);
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(1);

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

        ArgumentCaptor<String> pollContentCaptor = ArgumentCaptor.forClass(String.class);
        verify(channel, timeout(1000)).createMessage(pollContentCaptor.capture());

        assertThat(pollContentCaptor.getValue())
                .startsWith("Poll\n")
                .doesNotContain("<@&")
                .contains("Votes: (none)");

        Poll createdPoll = pollStore.openPolls().stream()
                .filter(p -> channelId.equals(p.getChannelId()))
                .findFirst()
                .orElseThrow();
        assertThat(createdPoll.getRoleIds()).isEmpty();
        assertThat(createdPoll.getRealDates()).contains(firstDate, lastDate);

        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenFirstSelectionIsEmpty_repliesWithValidationError() {
        FlowRuntime runtime = createRuntime();

        String userId = "flow-user-empty-first";
        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        runtime.slashEvents().tryEmitNext(slashWhen);

        SelectMenuInteractionEvent firstSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelect.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(firstSelect.getValues()).thenReturn(List.of());
        runtime.selectEvents().tryEmitNext(firstSelect);

        verify(firstSelect.reply().withEphemeral(true), timeout(1000)).withContent("No selection received.");
        assertThat(runtime.pollService().findWhenSession(userId)).isNotNull();

        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenFirstSelectionIsInvalid_repliesWithValidationError() {
        FlowRuntime runtime = createRuntime();

        String userId = "flow-user-invalid-first";
        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        runtime.slashEvents().tryEmitNext(slashWhen);

        SelectMenuInteractionEvent firstSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelect.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(firstSelect.getValues()).thenReturn(List.of("not-a-date"));
        runtime.selectEvents().tryEmitNext(firstSelect);

        verify(firstSelect.reply().withEphemeral(true), timeout(1000)).withContent("Invalid first date.");
        assertThat(runtime.pollService().findWhenSession(userId)).isNotNull();

        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenLastSelectionExceedsTwentyDayRange_repliesWithValidationError() {
        FlowRuntime runtime = createRuntime();

        String userId = "flow-user-oversized-range";
        List<String> upcoming = runtime.pollService().listUpcomingUtcDates(30);
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(20);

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
        when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of(lastDate));
        runtime.selectEvents().tryEmitNext(lastSelect);

        verify(lastSelect.reply().withEphemeral(true), timeout(1000)).withContent("Range must be 1-20 days inclusive.");
        assertThat(pollStore.openPolls()).isEmpty();
        assertThat(runtime.pollService().findWhenSession(userId)).isNotNull();

        runtime.close();
    }

    @Test
    void highLevelWhenFlow_exactlyTwentyDayRange_createsPollAndPersistsMessageId() throws Exception {
        FlowRuntime runtime = createRuntime();

        List<String> upcoming = runtime.pollService().listUpcomingUtcDates(30);
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(19);

        Poll poll = createPollThroughWhenFlow(runtime, "flow-user-exact-range", "9003", firstDate, lastDate, "95002");

        assertThat(poll.getRealDates()).hasSize(20);
        assertThat(poll.getMessageId()).isEqualTo("95002");
        assertThat(pollStore.findByMessageId("95002")).isPresent();

        runtime.close();
    }

    @Test
    void pollList_afterTwoPollsCreated_rendersNewestFirst() throws Exception {
        FlowRuntime runtime = createRuntime();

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

        runtime.close();
    }

    @Test
    void pollList_whenNoOpenPolls_returnsEmptyStateMessage() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent event = pollListEvent();
        runtime.slashEvents().tryEmitNext(event);

        ArgumentCaptor<String> replyCaptor = ArgumentCaptor.forClass(String.class);
        verify(event.reply().withEphemeral(true), timeout(1000)).withContent(replyCaptor.capture());
        assertThat(replyCaptor.getValue()).isEqualTo("No open polls.");

        runtime.close();
    }

    @Test
    void pollCommand_whenSubcommandMissing_repliesWithExplicitError() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of());
        runtime.slashEvents().tryEmitNext(event);

        verify(event.reply().withEphemeral(true), timeout(1000)).withContent("Missing subcommand");
        runtime.close();
    }

    @Test
    void pollCommand_whenSubcommandUnknown_repliesWithExplicitError() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption unknown = mock(ApplicationCommandInteractionOption.class);
        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(unknown));
        when(unknown.getName()).thenReturn("unexpected");
        runtime.slashEvents().tryEmitNext(event);

        verify(event.reply().withEphemeral(true), timeout(1000)).withContent("Unknown poll subcommand");
        runtime.close();
    }

    @Test
    void configDefaultRole_setShowAndClear_persistsAcrossSlashFlow() {
        FlowRuntime runtime = createRuntime();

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

        runtime.close();
    }

    @Test
    void configReminders_setAndShow_persistsEnabledIntervalAndStartTime() {
        FlowRuntime runtime = createRuntime();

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

        runtime.close();
    }

    @Test
    void configReady_setAndShow_persistsDelayParsingAndEnabledFlag() {
        FlowRuntime runtime = createRuntime();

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

        runtime.close();
    }

    @Test
    void configReminders_setInvalidStartTime_returnsValidationErrorAndDoesNotPersistInvalidValue() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent invalidStart = configRemindersEvent("set", true, 2L, "08:30", "config-user", "92014");
        runtime.slashEvents().tryEmitNext(invalidStart);

        verify(invalidStart.reply().withEphemeral(true), timeout(1000))
                .withContent("Invalid start_time. Use HH:mm with minutes at 00, or clear.");
        assertThat(pollStore.getChannelConfig("99102", "92014", ChannelConfigKeys.REMINDERS_START_TIME)).isEmpty();
        runtime.close();
    }

    @Test
    void configReady_setInvalidDelay_returnsValidationError() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent invalidDelay = configReadyEvent("set", true, "0", "config-user", "92015");
        runtime.slashEvents().tryEmitNext(invalidDelay);

        verify(invalidDelay.reply().withEphemeral(true), timeout(1000))
                .withContent("Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.");
        assertThat(pollStore.getChannelConfig("99103", "92015", ChannelConfigKeys.READY_DELAY_MS)).isEmpty();
        runtime.close();
    }

    @Test
    void pollRepost_whenDestinationProvided_repostsPollAndDeletesOldMessage() throws Exception {
        FlowRuntime runtime = createRuntime();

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

        runtime.close();
    }

    @Test
    void pollRepost_whenRequesterIsNotCreator_repliesWithAuthorizationError() throws Exception {
        FlowRuntime runtime = createRuntime();

        Poll poll = createPollThroughWhenFlow(runtime, "poll-repost-owner", "93301", "2026-10-23", "2026-10-24", "93302");
        MessageChannel destinationChannel = mock(MessageChannel.class);
        ChatInputInteractionEvent repostEvent = pollRepostEvent(
                client,
                poll.getId(),
                "93303",
                "different-user",
                "93301",
                destinationChannel
        );

        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent.reply().withEphemeral(true), timeout(1000)).withContent("Only the poll creator can repost.");
        assertThat(pollStore.findByMessageId("93302")).isPresent();
        runtime.close();
    }

    @Test
    void pollRepost_withoutDestinationOption_usesCurrentChannel() throws Exception {
        FlowRuntime runtime = createRuntime();

        String sourceChannelId = "93311";
        String currentChannelId = "93312";
        String oldMessageId = "93313";
        String newMessageId = "93314";
        Poll poll = createPollThroughWhenFlow(runtime, "poll-repost-current", sourceChannelId, "2026-10-25", "2026-10-26", oldMessageId);

        MessageChannel oldChannel = mock(MessageChannel.class);
        Message oldMessage = mock(Message.class);
        MessageChannel currentChannel = mock(MessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono(newMessageId);

        when(oldMessage.delete()).thenReturn(Mono.empty());
        when(oldChannel.getMessageById(Snowflake.of(oldMessageId))).thenReturn(Mono.just(oldMessage));
        when(client.getChannelById(Snowflake.of(sourceChannelId)).ofType(MessageChannel.class)).thenReturn(Mono.just(oldChannel));
        when(currentChannel.getId()).thenReturn(Snowflake.of(currentChannelId));
        when(currentChannel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);

        ChatInputInteractionEvent repostEvent = pollRepostEventWithoutDestination(
                client,
                poll.getId(),
                "poll-repost-current",
                sourceChannelId,
                currentChannel
        );
        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent.reply().withEphemeral(true), timeout(1000)).withContent("Poll reposted.");
        awaitPollLinkedToMessage(newMessageId);
        verify(oldMessage, timeout(1000)).delete();
        assertThat(pollStore.findByMessageId(newMessageId)).isPresent();
        assertThat(pollStore.findByMessageId(newMessageId).orElseThrow().getChannelId()).isEqualTo(currentChannelId);

        runtime.close();
    }

    @Test
    void pollRepost_whenDestinationIsNotTextSendable_repliesWithValidationError() throws Exception {
        FlowRuntime runtime = createRuntime();

        Poll poll = createPollThroughWhenFlow(runtime, "poll-repost-invalid-dest", "93321", "2026-10-27", "2026-10-28", "93322");
        ChatInputInteractionEvent repostEvent = pollRepostEventWithInvalidDestination(
                client,
                poll.getId(),
                "poll-repost-invalid-dest",
                "93321"
        );

        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent.reply().withEphemeral(true), timeout(1000))
                .withContent("Destination must be a text-sendable channel.");
        assertThat(pollStore.findByMessageId("93322")).isPresent();
        runtime.close();
    }

    @Test
    void pollRepost_whenPollIsClosed_repostsWithoutDeletingPreviousMessage() throws Exception {
        FlowRuntime runtime = createRuntime();

        String sourceChannelId = "93331";
        String destinationChannelId = "93332";
        String oldMessageId = "93333";
        String newMessageId = "93334";
        String creatorId = "poll-repost-closed";
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, sourceChannelId, "2026-10-29", "2026-10-30", oldMessageId);

        ButtonInteractionEvent closeEvent = closeButtonEvent(poll.getId(), creatorId, PermissionSet.none());
        InteractionCallbackSpecDeferEditMono closeDeferMono = mock(InteractionCallbackSpecDeferEditMono.class);
        when(closeEvent.deferEdit()).thenReturn(closeDeferMono);
        when(closeDeferMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        runtime.buttonEvents().tryEmitNext(closeEvent);
        awaitPollClosedState(poll.getId(), true);

        MessageChannel oldChannel = mock(MessageChannel.class);
        Message oldMessage = mock(Message.class);
        MessageChannel destinationChannel = mock(MessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono(newMessageId);
        when(oldChannel.getMessageById(Snowflake.of(oldMessageId))).thenReturn(Mono.just(oldMessage));
        when(client.getChannelById(Snowflake.of(sourceChannelId)).ofType(MessageChannel.class)).thenReturn(Mono.just(oldChannel));
        when(destinationChannel.getId()).thenReturn(Snowflake.of(destinationChannelId));
        when(destinationChannel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);
        when(createMono.withFiles(any(MessageCreateFields.File.class))).thenReturn(createMono);
        when(client.getChannelById(Snowflake.of(destinationChannelId)).ofType(MessageChannel.class)).thenReturn(Mono.just(destinationChannel));

        ChatInputInteractionEvent repostEvent = pollRepostEvent(client, poll.getId(), destinationChannelId, creatorId, sourceChannelId, destinationChannel);
        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent.reply().withEphemeral(true), timeout(1000)).withContent("Poll reposted.");
        awaitPollLinkedToMessage(newMessageId);
        verify(oldMessage, never()).delete();
        assertThat(pollStore.findByMessageId(newMessageId)).isPresent();

        runtime.close();
    }

    @Test
    void pollRepost_whenGridAttachmentIsAvailable_includesAttachmentOnPostedMessage() throws Exception {
        FlowRuntime runtime = createRuntime();

        String sourceChannelId = "93341";
        String destinationChannelId = "93342";
        String oldMessageId = "93343";
        String newMessageId = "93344";
        String creatorId = "poll-repost-grid";
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, sourceChannelId, "2026-10-31", "2026-11-01", oldMessageId);

        MessageChannel oldChannel = mock(MessageChannel.class);
        Message oldMessage = mock(Message.class);
        MessageChannel destinationChannel = mock(MessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono(newMessageId);
        MessageCreateFields.File gridFile = mock(MessageCreateFields.File.class);

        when(oldMessage.delete()).thenReturn(Mono.empty());
        when(oldChannel.getMessageById(Snowflake.of(oldMessageId))).thenReturn(Mono.just(oldMessage));
        when(client.getChannelById(Snowflake.of(sourceChannelId)).ofType(MessageChannel.class)).thenReturn(Mono.just(oldChannel));
        when(destinationChannel.getId()).thenReturn(Snowflake.of(destinationChannelId));
        when(destinationChannel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);
        when(createMono.withFiles(any(MessageCreateFields.File.class))).thenReturn(createMono);
        when(client.getChannelById(Snowflake.of(destinationChannelId)).ofType(MessageChannel.class)).thenReturn(Mono.just(destinationChannel));
        doReturn(Mono.just(Optional.of(gridFile)))
                .when(attachmentService)
                .buildGridImageFile(any(Poll.class), any(), eq(client));

        ChatInputInteractionEvent repostEvent = pollRepostEvent(client, poll.getId(), destinationChannelId, creatorId, sourceChannelId, destinationChannel);
        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent.reply().withEphemeral(true), timeout(1000)).withContent("Poll reposted.");
        verify(createMono, timeout(1000)).withFiles(gridFile);
        awaitPollLinkedToMessage(newMessageId);
        runtime.close();
    }

    @Test
    void remindCommand_unknownSubcommand_repliesWithExplicitError() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent remindUnknown = remindEvent("later", PermissionSet.of(Permission.ADMINISTRATOR), "93401", "93402", "93403");
        runtime.slashEvents().tryEmitNext(remindUnknown);

        verify(remindUnknown.reply().withEphemeral(true), timeout(1000)).withContent("Unknown remind subcommand");
        runtime.close();
    }

    @Test
    void remindCommand_whenSubcommandMissing_repliesWithSameUnknownSubcommandError() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent remindMissingSub = remindEventWithoutSubcommand(PermissionSet.of(Permission.ADMINISTRATOR), "93404", "93405", "93406");
        runtime.slashEvents().tryEmitNext(remindMissingSub);

        verify(remindMissingSub.reply().withEphemeral(true), timeout(1000)).withContent("Unknown remind subcommand");
        runtime.close();
    }

    @Test
    void remindCommand_whenNonAdmin_repliesAdminOnlyAndSkipsSweep() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent remindNow = remindEvent("now", PermissionSet.none(), "93411", "93412", "93413");
        runtime.slashEvents().tryEmitNext(remindNow);

        verify(remindNow.reply().withEphemeral(true), timeout(1000)).withContent("Admin only command.");
        verify(remindNow, never()).deferReply();
        runtime.close();
    }

    @Test
    void reopenPoll_contextMenu_whenClosed_reopensAndRefreshesMessage() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        FlowRuntime runtime = null;
        try {
            runtime = createRuntime();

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

            ButtonInteractionEvent closeEvent = closeButtonEvent(poll.getId(), creatorId, PermissionSet.none());
            InteractionCallbackSpecDeferEditMono closeDeferMono = mock(InteractionCallbackSpecDeferEditMono.class);
            when(closeEvent.deferEdit()).thenReturn(closeDeferMono);
            when(closeDeferMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));

            runtime.buttonEvents().tryEmitNext(closeEvent);
            assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isTrue();

            MessageInteractionEvent reopenEvent = reopenPollEvent("93102", "admin-reopen");
            runtime.messageEvents().tryEmitNext(reopenEvent);

            verify(reopenEvent.reply().withEphemeral(true), timeout(1000)).withContent(anyString());
            awaitPollClosedState(poll.getId(), false);
            Poll reopened = pollStore.findById(poll.getId()).orElseThrow();
            assertThat(reopened.getMessageId()).isEqualTo("93102");
            assertThat(reopened.isClosed()).isFalse();
        } finally {
            if (runtime != null) {
                runtime.close();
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
        FlowRuntime runtime = createRuntime();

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
        assertThat(pollStore.openPolls()).isEmpty();
        assertThat(runtime.pollService().findWhenSession("u-invalid-range")).isNotNull();
        runtime.close();
    }

    @Test
    void pollVoting_threePeopleAcrossFiveDays_starsOnlyDaysWithAllVoters() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        FlowRuntime runtime = null;
        try {
            runtime = createRuntime();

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

            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), dates.get(0), "1001"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), dates.get(1), "1001"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), dates.get(3), "1001"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), dates.get(0), "1002"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), dates.get(1), "1002"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), dates.get(2), "1002"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), dates.get(0), "1003"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), dates.get(2), "1003"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), dates.get(3), "1003"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), dates.get(4), "1003"));

            ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
            verify(editMono, timeout(1500).atLeastOnce()).withContentOrNull(contentCaptor.capture());
            String rendered = contentCaptor.getAllValues().getLast();

            assertThat(rendered.split("⭐ ", -1).length - 1).isEqualTo(1);
            assertThat(rendered).contains("⭐ " + DateUtil.dayMonthLabel(dates.getFirst()));
            assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(1)));
            assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(2)));
            assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(3)));
            assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(4)));

        } finally {
            if (runtime != null) {
                runtime.close();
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
            runtime = createRuntime();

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
                runtime.close();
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
            runtime = createRuntime();

            String channelId = "93011";
            String creatorId = "creator-close";
            String voterId = "late-voter";
            List<String> dates = List.of("2026-09-11", "2026-09-12");
            Poll poll = createPollThroughWhenFlow(runtime, creatorId, channelId, dates.getFirst(), dates.get(1), "93012");

            ButtonInteractionEvent closeEvent = closeButtonEvent(poll.getId(), creatorId, PermissionSet.none());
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
            assertThat(pollStore.findById(poll.getId()).orElseThrow().getSelections().getOrDefault(dates.getFirst(), Set.of()))
                    .doesNotContain(voterId);
            assertThat(pollStore.findById(poll.getId()).orElseThrow().voters()).doesNotContain(voterId);

        } finally {
            if (runtime != null) {
                runtime.close();
            }
        }
    }

    @Test
    void remindNow_unscopedPoll_mentionsOnlyMissingChannelMember() throws Exception {
        FlowRuntime runtime = createRuntime();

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
        assertThat(pollStore.findById(poll.getId()).orElseThrow().getReminderMessageId()).isEqualTo("8001");

        runtime.close();
    }

    @Test
    void remindNow_roleScopedPoll_ignoresMembersWithoutRole() throws Exception {
        FlowRuntime runtime = createRuntime();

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
        assertThat(pollStore.findById(poll.getId()).orElseThrow().getReminderMessageId()).isEqualTo("8002");

        runtime.close();
    }

    @Test
    void remindNow_unscopedPoll_ignoresPeopleOutsidePollChannel() throws Exception {
        FlowRuntime runtime = createRuntime();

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
        assertThat(pollStore.findById(poll.getId()).orElseThrow().getReminderMessageId()).isEqualTo("8003");

        runtime.close();
    }

    @Test
    void pollViewToggle_openPoll_switchesContentBetweenListAndGridAndBackAgain() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        FlowRuntime runtime = null;
        try {
            runtime = createRuntime();

            String channelId = "94001";
            String userId = "view-user";
            Poll poll = createPollThroughWhenFlow(runtime, userId, channelId, "2026-10-01", "2026-10-03", "94002");

            GuildMessageChannel guildChannel = mock(GuildMessageChannel.class);
            Message message = mock(Message.class);
            MessageEditMono editMono = mock(MessageEditMono.class);
            when(client.getChannelById(Snowflake.of(channelId)).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(guildChannel));
            when(guildChannel.getMessageById(Snowflake.of(poll.getMessageId()))).thenReturn(Mono.just(message));
            when(guildChannel.getMembers()).thenReturn(Flux.empty());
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
                runtime.close();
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
            runtime = createRuntime();

            String channelId = "94011";
            String creatorId = "view-creator";
            Poll poll = createPollThroughWhenFlow(runtime, creatorId, channelId, "2026-10-11", "2026-10-12", "94012");

            ButtonInteractionEvent closeEvent = closeButtonEvent(poll.getId(), creatorId, PermissionSet.none());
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
            assertThat(pollStore.findById(poll.getId()).orElseThrow().getViewMode()).isEqualTo(Poll.ViewMode.LIST);
            assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isTrue();
        } finally {
            if (runtime != null) {
                runtime.close();
            }
        }
    }

    @Test
    void readyReconciliation_startup_closesPollWithoutMessageId() throws Exception {
        Poll orphan = pollStore.createPoll("95001", "95011", List.of("2026-10-21"), null);
        FlowRuntime runtime = createRuntime();

        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);
        runtime.readyEvents().tryEmitNext(readyEvent);

        awaitPollClosedState(orphan.getId(), true);
        runtime.close();
    }

    @Test
    void readyReconciliation_unknownMessageError_closesStalePoll() throws Exception {
        Poll stale = pollStore.createPoll("95002", "95012", List.of("2026-10-22"), null);
        pollStore.setMessageAndChannel(stale.getId(), "95002", "95003");

        GuildMessageChannel guildChannel = mock(GuildMessageChannel.class);
        when(client.getChannelById(Snowflake.of("95002")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(guildChannel));
        when(guildChannel.getMessageById(Snowflake.of("95003"))).thenReturn(Mono.error(new RuntimeException("Unknown Message")));

        FlowRuntime runtime = createRuntime();
        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);
        runtime.readyEvents().tryEmitNext(readyEvent);

        awaitPollClosedState(stale.getId(), true);
        runtime.close();
    }

    @Test
    void readyReconciliation_unexpectedFetchError_keepsPollOpen() throws Exception {
        Poll poll = pollStore.createPoll("95004", "95014", List.of("2026-10-23"), null);
        pollStore.setMessageAndChannel(poll.getId(), "95004", "95005");

        GuildMessageChannel guildChannel = mock(GuildMessageChannel.class);
        when(client.getChannelById(Snowflake.of("95004")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(guildChannel));
        when(guildChannel.getMessageById(Snowflake.of("95005"))).thenReturn(Mono.error(new RuntimeException("Gateway timeout")));

        FlowRuntime runtime = createRuntime();
        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);
        runtime.readyEvents().tryEmitNext(readyEvent);

        assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isFalse();
        runtime.close();
    }

    @Test
    void pollControls_toggle_whenCustomIdIsMalformed_repliesWithValidationError() {
        FlowRuntime runtime = createRuntime();
        int beforeCount = pollStore.openPolls().size();

        ButtonInteractionEvent malformed = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        when(malformed.getCustomId()).thenReturn(InteractionIds.TOGGLE_PREFIX + "malformed");
        when(malformed.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);

        runtime.buttonEvents().tryEmitNext(malformed);

        verify(replyMono, timeout(1000)).withContent("Invalid vote action.");
        assertThat(pollStore.openPolls()).hasSize(beforeCount);
        runtime.close();
    }

    @Test
    void pollControls_close_whenPollMissing_repliesNotFound() {
        FlowRuntime runtime = createRuntime();
        int beforeCount = pollStore.openPolls().size();

        ButtonInteractionEvent closeMissing = closeButtonEvent("missing-poll-id", "95021", PermissionSet.none());
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        when(closeMissing.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);

        runtime.buttonEvents().tryEmitNext(closeMissing);

        verify(replyMono, timeout(1000)).withContent("Poll not found.");
        assertThat(pollStore.openPolls()).hasSize(beforeCount);
        runtime.close();
    }

    @Test
    void reopenPoll_contextMenu_requiresAdminPermissions() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = createPollThroughWhenFlow(runtime, "95031", "95032", "2026-10-24", "2026-10-24", "95033");

        MessageInteractionEvent reopenNonAdmin = reopenPollEvent("Reopen poll", poll.getMessageId(), "95034", PermissionSet.none());
        runtime.messageEvents().tryEmitNext(reopenNonAdmin);

        verify(reopenNonAdmin.reply().withEphemeral(true), timeout(1000)).withContent("Only admins can reopen polls.");
        assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isFalse();
        runtime.close();
    }

    @Test
    void reopenPoll_contextMenu_whenAlreadyOpen_refreshesAndReplies() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        FlowRuntime runtime = null;
        try {
            runtime = createRuntime();
            Poll poll = createPollThroughWhenFlow(runtime, "95041", "95042", "2026-10-25", "2026-10-25", "95043");

            GuildMessageChannel guildChannel = mock(GuildMessageChannel.class);
            Message message = mock(Message.class);
            MessageEditMono editMono = mock(MessageEditMono.class);
            when(client.getChannelById(Snowflake.of("95042")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(guildChannel));
            when(guildChannel.getMessageById(Snowflake.of("95043"))).thenReturn(Mono.just(message));
            when(guildChannel.getGuild()).thenReturn(Mono.empty());
            when(message.edit()).thenReturn(editMono);
            when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
            when(editMono.withComponents(anyList())).thenReturn(editMono);
            when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
            when(editMono.then()).thenReturn(Mono.empty());

            MessageInteractionEvent reopen = reopenPollEvent("Reopen poll", poll.getMessageId(), "95044",
                    PermissionSet.of(Permission.ADMINISTRATOR));
            runtime.messageEvents().tryEmitNext(reopen);

            verify(reopen.reply().withEphemeral(true), timeout(1000))
                    .withContent("Poll is already open. Poll message refreshed.");
            assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isFalse();
            assertThat(pollStore.findById(poll.getId()).orElseThrow().getViewMode()).isEqualTo(Poll.ViewMode.LIST);
        } finally {
            if (runtime != null) {
                runtime.close();
            }
            if (previousDelay == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previousDelay);
            }
        }
    }

    @Test
    void highLevelWhenFlow_whenLastSelectHasNoChannelContext_doesNotPersistPoll() {
        FlowRuntime runtime = createRuntime();
        String userId = "95051";

        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        runtime.slashEvents().tryEmitNext(slashWhen);

        SelectMenuInteractionEvent firstSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelect.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(firstSelect.getValues()).thenReturn(List.of("2026-10-26"));
        runtime.selectEvents().tryEmitNext(firstSelect);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono failedCreateMono = failedMessageCreateMono(new RuntimeException("message post denied"));
        when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of("2026-10-26"));
        when(lastSelect.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(lastSelect.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("95053")));
        when(lastSelect.getInteraction().getChannel()).thenReturn(Mono.empty());
        runtime.selectEvents().tryEmitNext(lastSelect);

        assertThat(pollStore.openPolls()).isEmpty();
        runtime.close();
    }

    @Test
    void pollViewToggle_gridMode_resolvesGuildAndUserProfiles_andAttachesGridImage() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        FlowRuntime runtime = null;
        try {
            runtime = createRuntime();
            Poll poll = createPollThroughWhenFlow(runtime, "96001", "96002", "2026-11-01", "2026-11-02", "96003");

            Guild guild = mock(Guild.class);
            GuildMessageChannel guildChannel = mock(GuildMessageChannel.class);
            Message message = mock(Message.class);
            MessageEditMono editMono = mock(MessageEditMono.class);
            Member member = mock(Member.class);
            User fallbackUser = mock(User.class);

            when(client.getChannelById(Snowflake.of("96002")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(guildChannel));
            when(guildChannel.getMessageById(Snowflake.of("96003"))).thenReturn(Mono.just(message));
            when(guildChannel.getMembers()).thenReturn(Flux.empty());
            when(guildChannel.getGuild()).thenReturn(Mono.just(guild));
            when(guild.getId()).thenReturn(Snowflake.of("96004"));
            when(client.getGuildById(Snowflake.of("96004"))).thenReturn(Mono.just(guild));
            when(guild.getMemberById(Snowflake.of("96005"))).thenReturn(Mono.just(member));
            when(guild.getMemberById(Snowflake.of("96006"))).thenReturn(Mono.error(new RuntimeException("member not cached")));
            when(client.getUserById(Snowflake.of("96006"))).thenReturn(Mono.just(fallbackUser));

            when(member.getDisplayName()).thenReturn("Alpha Team / Long Label");
            when(member.getEffectiveAvatarUrl()).thenReturn(" ");
            when(fallbackUser.getGlobalName()).thenReturn(Optional.of("Beta Person"));
            when(fallbackUser.getUsername()).thenReturn("beta");
            when(fallbackUser.getAvatarUrl()).thenReturn("");

            when(message.edit()).thenReturn(editMono);
            when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
            when(editMono.withComponents(anyList())).thenReturn(editMono);
            when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
            when(editMono.withFiles(any(MessageCreateFields.File.class))).thenReturn(editMono);
            when(editMono.then()).thenReturn(Mono.empty());

            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), "2026-11-01", "96005"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), "2026-11-02", "96006"));
            runtime.buttonEvents().tryEmitNext(viewToggleEvent(poll.getId(), "96001"));

            awaitPollViewMode(poll.getId(), Poll.ViewMode.GRID);
            verify(editMono, timeout(1500).atLeastOnce()).withFiles(any(MessageCreateFields.File.class));
        } finally {
            if (runtime != null) {
                runtime.close();
            }
            if (previousDelay == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previousDelay);
            }
        }
    }

    @Test
    void pollControls_toggle_whenDateIsInvalid_repliesRejected() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = createPollThroughWhenFlow(runtime, "97001", "97002", "2026-11-05", "2026-11-06", "97003");
        Poll before = pollStore.findById(poll.getId()).orElseThrow();

        ButtonInteractionEvent invalidDateVote = voteEvent(poll.getId(), "2026-12-31", "97004");
        runtime.buttonEvents().tryEmitNext(invalidDateVote);

        verify(invalidDateVote.reply().withEphemeral(true), timeout(1000))
                .withContent("Vote rejected. Poll may be closed or date invalid.");
        Poll after = pollStore.findById(poll.getId()).orElseThrow();
        assertThat(after.getSelections()).isEqualTo(before.getSelections());
        assertThat(after.voters()).isEmpty();
        runtime.close();
    }

    @Test
    void pollControls_toggleAll_whenPollMissing_repliesRejected() {
        FlowRuntime runtime = createRuntime();
        int beforeCount = pollStore.openPolls().size();

        ButtonInteractionEvent toggleMissing = toggleAllEvent("missing-toggle-poll", "97011");
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        when(toggleMissing.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);

        runtime.buttonEvents().tryEmitNext(toggleMissing);

        verify(replyMono, timeout(1000)).withContent("Toggle all rejected. Poll may be closed or missing.");
        assertThat(pollStore.openPolls()).hasSize(beforeCount);
        runtime.close();
    }

    @Test
    void pollControls_close_whenAlreadyClosed_repliesExplicitError() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = createPollThroughWhenFlow(runtime, "97021", "97022", "2026-11-07", "2026-11-07", "97023");

        ButtonInteractionEvent firstClose = closeButtonEvent(poll.getId(), "97021", PermissionSet.none());
        InteractionCallbackSpecDeferEditMono deferMono = mock(InteractionCallbackSpecDeferEditMono.class);
        when(firstClose.deferEdit()).thenReturn(deferMono);
        when(deferMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        runtime.buttonEvents().tryEmitNext(firstClose);
        awaitPollClosedState(poll.getId(), true);

        ButtonInteractionEvent secondClose = closeButtonEvent(poll.getId(), "97021", PermissionSet.none());
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        when(secondClose.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);
        runtime.buttonEvents().tryEmitNext(secondClose);

        verify(replyMono, timeout(1000)).withContent("Poll is already closed.");
        assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isTrue();
        runtime.close();
    }

    @Test
    void reopenPoll_contextMenu_whenTargetIsNotPoll_repliesExplicitError() {
        FlowRuntime runtime = createRuntime();
        int beforeCount = pollStore.openPolls().size();

        MessageInteractionEvent reopenNotPoll = reopenPollEvent("Reopen poll", "97999", "97031",
                PermissionSet.of(Permission.ADMINISTRATOR));
        runtime.messageEvents().tryEmitNext(reopenNotPoll);

        verify(reopenNotPoll.reply().withEphemeral(true), timeout(1000)).withContent("Selected message is not a poll.");
        assertThat(pollStore.openPolls()).hasSize(beforeCount);
        runtime.close();
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void highLevelWhenFlow_firstDateNavigation_updatesPagedMenuWithoutCreatingPoll() {
        FlowRuntime runtime = createRuntime();
        String userId = "97041";

        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        runtime.slashEvents().tryEmitNext(slashWhen);

        SelectMenuInteractionEvent firstSelectNav = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelectNav.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelectNav.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(firstSelectNav.getValues()).thenReturn(List.of(InteractionIds.NAV_FIRST_NEXT));
        runtime.selectEvents().tryEmitNext(firstSelectNav);

        ArgumentCaptor<List> componentsCaptor = ArgumentCaptor.forClass(List.class);
        verify(firstSelectNav.edit().withContent("Select a date range"), timeout(1000)).withComponents(componentsCaptor.capture());
        List<ActionRow> rows = (List<ActionRow>) (List<?>) componentsCaptor.getValue();
        SelectMenu firstMenu = (SelectMenu) rows.getFirst().getChildren().getFirst();
        SelectMenu lastMenu = (SelectMenu) rows.get(1).getChildren().getFirst();

        assertThat(firstMenu.getCustomId()).isEqualTo(InteractionIds.WHEN_FIRST);
        assertThat(lastMenu.isDisabled()).isTrue();
        assertThat(pollStore.openPolls()).isEmpty();
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_lastSelectWithoutFirstDate_repliesExplicitError() {
        FlowRuntime runtime = createRuntime();

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn("97051");
        when(lastSelect.getValues()).thenReturn(List.of("2026-11-10"));
        runtime.selectEvents().tryEmitNext(lastSelect);

        verify(lastSelect.reply().withEphemeral(true), timeout(1000))
                .withContent("Select first date before selecting last date.");
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenPollPostFails_rollsBackCreatedPoll() {
        FlowRuntime runtime = createRuntime();
        String userId = "97061";

        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        runtime.slashEvents().tryEmitNext(slashWhen);

        SelectMenuInteractionEvent firstSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelect.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(firstSelect.getValues()).thenReturn(List.of("2026-11-11"));
        runtime.selectEvents().tryEmitNext(firstSelect);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono failedCreateMono = failedMessageCreateMono(new RuntimeException("message post denied"));
        when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of("2026-11-12"));
        when(lastSelect.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(lastSelect.getInteraction().getGuildId()).thenReturn(Optional.empty());
        when(lastSelect.getInteraction().getChannel()).thenReturn(Mono.just(channel));
        when(channel.getId()).thenReturn(Snowflake.of("97062"));
        when(channel.createMessage(anyString())).thenReturn(failedCreateMono);

        runtime.selectEvents().tryEmitNext(lastSelect);

        assertThat(pollStore.openPolls()).isEmpty();
        runtime.close();
    }

    @Test
    void pollViewToggle_gridMode_withInvalidVoterId_fallsBackWithoutBreakingRefresh() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        FlowRuntime runtime = null;
        try {
            runtime = createRuntime();
            Poll poll = createPollThroughWhenFlow(runtime, "97071", "97072", "2026-11-13", "2026-11-14", "97073");

            GuildMessageChannel guildChannel = mock(GuildMessageChannel.class);
            Message message = mock(Message.class);
            MessageEditMono editMono = mock(MessageEditMono.class);
            when(client.getChannelById(Snowflake.of("97072")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(guildChannel));
            when(guildChannel.getMessageById(Snowflake.of("97073"))).thenReturn(Mono.just(message));
            when(guildChannel.getMembers()).thenReturn(Flux.empty());
            when(guildChannel.getGuild()).thenReturn(Mono.empty());
            when(message.edit()).thenReturn(editMono);
            when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
            when(editMono.withComponents(anyList())).thenReturn(editMono);
            when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
            when(editMono.withFiles(any(MessageCreateFields.File.class))).thenReturn(editMono);
            when(editMono.then()).thenReturn(Mono.empty());

            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), "2026-11-13", "bad-user-id"));
            runtime.buttonEvents().tryEmitNext(viewToggleEvent(poll.getId(), "97071"));

            awaitPollViewMode(poll.getId(), Poll.ViewMode.GRID);
            verify(editMono, timeout(1500).atLeastOnce()).withFiles(any(MessageCreateFields.File.class));
        } finally {
            if (runtime != null) {
                runtime.close();
            }
            if (previousDelay == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previousDelay);
            }
        }
    }

    @Test
    void highLevelWhenFlow_lastSelect_whenSelectionIsEmpty_repliesWithValidationAndKeepsSessionState() {
        FlowRuntime runtime = createRuntime();
        String userId = "98011";

        ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashWhen.getCommandName()).thenReturn("when");
        when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        runtime.slashEvents().tryEmitNext(slashWhen);

        String firstDate = runtime.pollService().listUpcomingUtcDates(3).getFirst();
        SelectMenuInteractionEvent firstSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelect.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(firstSelect.getValues()).thenReturn(List.of(firstDate));
        runtime.selectEvents().tryEmitNext(firstSelect);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of());
        runtime.selectEvents().tryEmitNext(lastSelect);

        verify(lastSelect.reply().withEphemeral(true), timeout(1000)).withContent("No selection received.");
        assertThat(pollStore.openPolls()).isEmpty();
        SessionStore.Session session = runtime.pollService().findWhenSession(userId);
        assertThat(session).isNotNull();
        assertThat(session.getFirstDate()).isEqualTo(firstDate);
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_deleteDeferredReplyFailure_stillPersistsPollAndClearsSession() {
        FlowRuntime runtime = createRuntime();
        String userId = "98021";
        String channelId = "98022";
        String firstDate = "2026-11-20";
        String messageId = "98023";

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
        MessageCreateMono createMono = completedMessageCreateMono(messageId);

        when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of(firstDate));
        when(lastSelect.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(lastSelect.deleteReply()).thenReturn(Mono.error(new RuntimeException("delete reply denied")));
        when(lastSelect.getInteraction().getGuildId()).thenReturn(Optional.empty());
        when(lastSelect.getInteraction().getChannel()).thenReturn(Mono.just(channel));
        when(channel.getId()).thenReturn(Snowflake.of(channelId));
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);

        runtime.selectEvents().tryEmitNext(lastSelect);

        verify(channel, timeout(1000)).createMessage(anyString());
        assertThat(pollStore.findByMessageId(messageId)).isPresent();
        assertThat(runtime.pollService().findWhenSession(userId)).isNull();
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenDefaultRoleConfigured_appliesRoleAndRetainsMentionAfterVoteRefresh() throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        FlowRuntime runtime = null;
        try {
            String guildId = "98031";
            String channelId = "98032";
            String roleId = "98039";
            String creatorId = "98033";
            String messageId = "98034";
            String date = "2026-11-21";
            pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.DEFAULT_ROLE, roleId);

            runtime = createRuntime();

            ChatInputInteractionEvent slashWhen = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
            when(slashWhen.getCommandName()).thenReturn("when");
            when(slashWhen.getInteraction().getUser().getId().asString()).thenReturn(creatorId);
            when(slashWhen.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
            runtime.slashEvents().tryEmitNext(slashWhen);

            SelectMenuInteractionEvent firstSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
            when(firstSelect.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
            when(firstSelect.getInteraction().getUser().getId().asString()).thenReturn(creatorId);
            when(firstSelect.getValues()).thenReturn(List.of(date));
            runtime.selectEvents().tryEmitNext(firstSelect);

            SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
            MessageChannel channel = mock(MessageChannel.class);
            InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
            MessageCreateMono createMono = completedMessageCreateMono(messageId);
            ArgumentCaptor<String> initialContentCaptor = ArgumentCaptor.forClass(String.class);

            when(lastSelect.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
            when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(creatorId);
            when(lastSelect.getValues()).thenReturn(List.of(date));
            when(lastSelect.deferEdit()).thenReturn(deferEditMono);
            when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
            when(lastSelect.deleteReply()).thenReturn(Mono.empty());
            when(lastSelect.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of(guildId)));
            when(lastSelect.getInteraction().getChannel()).thenReturn(Mono.just(channel));
            when(channel.getId()).thenReturn(Snowflake.of(channelId));
            when(channel.createMessage(initialContentCaptor.capture())).thenReturn(createMono);
            when(createMono.withComponents(anyList())).thenReturn(createMono);

            runtime.selectEvents().tryEmitNext(lastSelect);

            verify(channel, timeout(1000)).createMessage(anyString());
            Poll poll = pollStore.findByMessageId(messageId).orElseThrow();
            assertThat(poll.getRoleIds()).containsExactly(roleId);
            assertThat(initialContentCaptor.getValue()).startsWith("<@&" + roleId + ">\nPoll\n");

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

            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98035"));

            ArgumentCaptor<String> refreshContentCaptor = ArgumentCaptor.forClass(String.class);
            verify(editMono, timeout(1500).atLeastOnce()).withContentOrNull(refreshContentCaptor.capture());
            assertThat(refreshContentCaptor.getAllValues())
                    .anyMatch(content -> content.startsWith("<@&" + roleId + ">\nPoll\n"));
            assertThat(pollStore.findById(poll.getId()).orElseThrow().getSelections().getOrDefault(date, Set.of()))
                    .contains("98035");
        } finally {
            if (runtime != null) {
                runtime.close();
            }
            if (previousDelay == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previousDelay);
            }
        }
    }

    @Test
    void highLevelWhenFlow_twoUsersInterleavedSelections_createIndependentPolls() throws Exception {
        FlowRuntime runtime = createRuntime();
        List<String> dates = runtime.pollService().listUpcomingUtcDates(8);
        String firstDateA = dates.get(1);
        String lastDateA = dates.get(2);
        String firstDateB = dates.get(3);
        String lastDateB = dates.get(4);

        ChatInputInteractionEvent slashA = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashA.getCommandName()).thenReturn("when");
        when(slashA.getInteraction().getUser().getId().asString()).thenReturn("98101");
        when(slashA.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        runtime.slashEvents().tryEmitNext(slashA);

        ChatInputInteractionEvent slashB = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(slashB.getCommandName()).thenReturn("when");
        when(slashB.getInteraction().getUser().getId().asString()).thenReturn("98102");
        when(slashB.getOptionAsSnowflake("role")).thenReturn(Optional.empty());
        runtime.slashEvents().tryEmitNext(slashB);

        SelectMenuInteractionEvent firstSelectA = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelectA.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelectA.getInteraction().getUser().getId().asString()).thenReturn("98101");
        when(firstSelectA.getValues()).thenReturn(List.of(firstDateA));
        runtime.selectEvents().tryEmitNext(firstSelectA);

        SelectMenuInteractionEvent firstSelectB = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(firstSelectB.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(firstSelectB.getInteraction().getUser().getId().asString()).thenReturn("98102");
        when(firstSelectB.getValues()).thenReturn(List.of(firstDateB));
        runtime.selectEvents().tryEmitNext(firstSelectB);

        SelectMenuInteractionEvent lastSelectA = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channelA = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferA = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono createA = completedMessageCreateMono("98103");
        when(lastSelectA.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelectA.getInteraction().getUser().getId().asString()).thenReturn("98101");
        when(lastSelectA.getValues()).thenReturn(List.of(lastDateA));
        when(lastSelectA.deferEdit()).thenReturn(deferA);
        when(deferA.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(lastSelectA.deleteReply()).thenReturn(Mono.empty());
        when(lastSelectA.getInteraction().getGuildId()).thenReturn(Optional.empty());
        when(lastSelectA.getInteraction().getChannel()).thenReturn(Mono.just(channelA));
        when(channelA.getId()).thenReturn(Snowflake.of("98111"));
        when(channelA.createMessage(anyString())).thenReturn(createA);
        when(createA.withComponents(anyList())).thenReturn(createA);

        SelectMenuInteractionEvent lastSelectB = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channelB = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferB = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono createB = completedMessageCreateMono("98104");
        when(lastSelectB.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(lastSelectB.getInteraction().getUser().getId().asString()).thenReturn("98102");
        when(lastSelectB.getValues()).thenReturn(List.of(lastDateB));
        when(lastSelectB.deferEdit()).thenReturn(deferB);
        when(deferB.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(lastSelectB.deleteReply()).thenReturn(Mono.empty());
        when(lastSelectB.getInteraction().getGuildId()).thenReturn(Optional.empty());
        when(lastSelectB.getInteraction().getChannel()).thenReturn(Mono.just(channelB));
        when(channelB.getId()).thenReturn(Snowflake.of("98112"));
        when(channelB.createMessage(anyString())).thenReturn(createB);
        when(createB.withComponents(anyList())).thenReturn(createB);

        runtime.selectEvents().tryEmitNext(lastSelectA);
        runtime.selectEvents().tryEmitNext(lastSelectB);

        awaitPollLinkedToMessage("98103");
        awaitPollLinkedToMessage("98104");

        Poll pollA = pollStore.findByMessageId("98103").orElseThrow();
        Poll pollB = pollStore.findByMessageId("98104").orElseThrow();
        assertThat(pollA.getCreatorId()).isEqualTo("98101");
        assertThat(pollA.getChannelId()).isEqualTo("98111");
        assertThat(pollA.getRealDates()).containsExactly(firstDateA, lastDateA);
        assertThat(pollB.getCreatorId()).isEqualTo("98102");
        assertThat(pollB.getChannelId()).isEqualTo("98112");
        assertThat(pollB.getRealDates()).containsExactly(firstDateB, lastDateB);
        runtime.close();
    }

    @Test
    void pollVoting_rapidMixedTogglesFromManyPeople_preservesConsistentFinalSelections() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = createPollThroughWhenFlow(runtime, "98201", "98202", "2026-11-22", "2026-11-22", "98203");

        String date = "2026-11-22";
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98211"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98212"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98211"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98213"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98213"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98213"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98214"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98214"));

        Poll updated = pollStore.findById(poll.getId()).orElseThrow();
        assertThat(updated.getSelections().getOrDefault(date, Set.of())).containsExactlyInAnyOrder("98212", "98213");
        assertThat(updated.voters()).containsExactlyInAnyOrder("98212", "98213");
        runtime.close();
    }

    private FlowRuntime createRuntime() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getDefaultListableBeanFactory().registerSingleton("pollStore", pollStore);
        context.registerBean(SessionStore.class, SessionStore::new);
        context.getDefaultListableBeanFactory().registerSingleton("gatewayDiscordClient", client);
        RestClient restClient = mock(RestClient.class);
        context.getDefaultListableBeanFactory().registerSingleton("restClient", restClient);
        context.getDefaultListableBeanFactory().registerSingleton("pollAttachmentService", attachmentService);

        context.registerBean(GlobalCommandRegistrar.class);

        ClassPathBeanDefinitionScanner scanner = new ClassPathBeanDefinitionScanner(context);
        scanner.addExcludeFilter(new AssignableTypeFilter(PollAttachmentService.class));
        scanner.scan(
                "dev.fotoply.discord.service",
                "dev.fotoply.discord.listeners",
                "dev.fotoply.discord.listeners.slash"
        );
        context.refresh();

        PollService pollService = context.getBean(PollService.class);
        return new FlowRuntime(context, readyEvents, slashEvents, selectEvents, buttonEvents, messageEvents, pollService);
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

    private static ChatInputInteractionEvent pollRepostEventWithoutDestination(GatewayDiscordClient client,
                                                                               String pollId,
                                                                               String userId,
                                                                               String channelId,
                                                                               MessageChannel currentChannel) {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption idOption = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue idValue = mock(ApplicationCommandInteractionOptionValue.class);
        Member member = mock(Member.class);

        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(sub.getName()).thenReturn("repost");
        when(sub.getOption("id")).thenReturn(Optional.of(idOption));
        when(idOption.getValue()).thenReturn(Optional.of(idValue));
        when(idValue.asString()).thenReturn(pollId);
        when(sub.getOption("channel")).thenReturn(Optional.empty());
        when(event.getInteraction().getChannel().ofType(MessageChannel.class)).thenReturn(Mono.just(currentChannel));
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of(channelId));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("99311")));
        when(event.getClient()).thenReturn(client);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        return event;
    }

    private static ChatInputInteractionEvent pollRepostEventWithInvalidDestination(GatewayDiscordClient client,
                                                                                    String pollId,
                                                                                    String userId,
                                                                                    String channelId) {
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
        when(channelValue.asChannel().ofType(MessageChannel.class)).thenReturn(Mono.empty());
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of(channelId));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("99321")));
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

    private static ChatInputInteractionEvent remindEvent(String subcommand,
                                                         PermissionSet permissions,
                                                         String channelId,
                                                         String userId,
                                                         String guildId) {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        Member member = mock(Member.class);

        when(sub.getName()).thenReturn(subcommand);
        when(event.getCommandName()).thenReturn("remind");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of(channelId));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of(guildId)));
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(permissions));
        return event;
    }

    private static ChatInputInteractionEvent remindEventWithoutSubcommand(PermissionSet permissions,
                                                                          String channelId,
                                                                          String userId,
                                                                          String guildId) {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);

        when(event.getCommandName()).thenReturn("remind");
        when(event.getOptions()).thenReturn(List.of());
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of(channelId));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of(guildId)));
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(permissions));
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
        return reopenPollEvent("Reopen poll", messageId, userId, PermissionSet.of(Permission.ADMINISTRATOR));
    }

    private static MessageInteractionEvent reopenPollEvent(String commandName,
                                                           String messageId,
                                                           String userId,
                                                           PermissionSet permissions) {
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

        when(event.getCommandName()).thenReturn(commandName);
        when(event.getResolvedMessage()).thenReturn(message);
        when(message.getId()).thenReturn(Snowflake.of(messageId));
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(permissions));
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

    @SuppressWarnings("unchecked")
    private static MessageCreateMono failedMessageCreateMono(RuntimeException error) {
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        doAnswer(invocation -> {
            CoreSubscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onError(error);
            return null;
        }).when(createMono).subscribe((CoreSubscriber<? super Message>) any());
        doAnswer(invocation -> {
            Subscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onError(error);
            return null;
        }).when(createMono).subscribe((Subscriber<? super Message>) any());
        when(createMono.flatMap(any(Function.class))).thenReturn(Mono.error(error));
        return createMono;
    }

    private record FlowRuntime(
            AnnotationConfigApplicationContext context,
            Sinks.Many<ReadyEvent> readyEvents,
            Sinks.Many<ChatInputInteractionEvent> slashEvents,
            Sinks.Many<SelectMenuInteractionEvent> selectEvents,
            Sinks.Many<ButtonInteractionEvent> buttonEvents,
            Sinks.Many<MessageInteractionEvent> messageEvents,
            PollService pollService
    ) implements AutoCloseable {

        @Override
        public void close() {
            context.close();
        }
    }

    static ButtonInteractionEvent closeButtonEvent(String pollId, String userId, PermissionSet permissions) {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);
        when(member.getBasePermissions()).thenReturn(Mono.just(permissions));

        when(event.getCustomId()).thenReturn(InteractionIds.CLOSE_PREFIX + pollId);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        return event;
    }
}


