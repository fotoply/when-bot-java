package dev.fotoply.discord.listeners;

import dev.fotoply.discord.DeferredReplies;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.GlobalCommandRegistrar;
import dev.fotoply.discord.MutableClock;
import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PollAttachmentService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReminderScheduler;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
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
import discord4j.core.object.entity.channel.Channel;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.*;
import discord4j.rest.RestClient;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static dev.fotoply.discord.TestDates.date;
import static dev.fotoply.discord.TestDates.dates;

@Timeout(5)
class FullFlowTest {

    /** The guild every flow runs in unless a test says otherwise. */
    private static final String FLOW_GUILD_ID = "99001";

    /** The bot's clock in every flow; tests move it instead of waiting. It starts at the real time. */
    private final MutableClock clock = new MutableClock();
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
        pollStore = new PollStore(new ObjectMapper().findAndRegisterModules(), clock);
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
        wireGatewayEvents();
    }

    private void wireGatewayEvents() {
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
        Poll poll = pollStore.createPoll("channel-1", "creator-1", dates("2026-04-19"), null);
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
        Poll poll = pollStore.createPoll("channel-1", "creator-1", dates("2026-04-19"), null);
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
        List<String> upcoming = isoDates(runtime.pollService().listUpcomingUtcDates(5));
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(1);

        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, roleId));
        assertThat(setup.last().isDisabled()).isTrue();

        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, userId, firstDate);
        assertThat(afterFirst.last().isDisabled()).isFalse();
        assertThat(afterFirst.last().getOptions()).extracting(SelectMenu.Option::getValue).contains(lastDate);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono createMono = mock(MessageCreateMono.class);

        when(lastSelect.getCustomId()).thenReturn(afterFirst.last().getCustomId());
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
        assertThat(createdPoll.getDates()).contains(date(firstDate), date(lastDate));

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
        List<String> upcoming = isoDates(runtime.pollService().listUpcomingUtcDates(5));
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(1);

        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, null));

        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, userId, firstDate);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono createMono = mock(MessageCreateMono.class);

        when(lastSelect.getCustomId()).thenReturn(afterFirst.last().getCustomId());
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
        assertThat(createdPoll.getDates()).contains(date(firstDate), date(lastDate));

        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenFirstSelectionIsEmpty_repliesWithValidationError() {
        FlowRuntime runtime = createRuntime();

        String userId = "flow-user-empty-first";
        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, null));

        SelectMenuInteractionEvent firstSelect = firstDateSelect(setup, userId);
        runtime.selectEvents().tryEmitNext(firstSelect);

        verify(firstSelect.reply().withEphemeral(true), timeout(1000)).withContent("No selection received.");
        verify(firstSelect, never()).edit();
        assertThat(pollStore.openPolls()).isEmpty();

        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenFirstSelectionIsInvalid_repliesWithValidationError() {
        FlowRuntime runtime = createRuntime();

        String userId = "flow-user-invalid-first";
        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, null));

        SelectMenuInteractionEvent firstSelect = firstDateSelect(setup, userId, "not-a-date");
        runtime.selectEvents().tryEmitNext(firstSelect);

        verify(firstSelect.reply().withEphemeral(true), timeout(1000)).withContent("That date is no longer available. Run /when again.");
        verify(firstSelect, never()).edit();
        assertThat(pollStore.openPolls()).isEmpty();

        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenLastSelectionExceedsTwentyDayRange_repliesWithValidationError() {
        FlowRuntime runtime = createRuntime();

        String userId = "flow-user-oversized-range";
        List<String> upcoming = isoDates(runtime.pollService().listUpcomingUtcDates(30));
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(20);

        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, null));

        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, userId, firstDate);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(lastSelect.getCustomId()).thenReturn(afterFirst.last().getCustomId());
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of(lastDate));
        runtime.selectEvents().tryEmitNext(lastSelect);

        verify(lastSelect.reply().withEphemeral(true), timeout(1000)).withContent("Range must be 1-20 days inclusive.");
        assertThat(pollStore.openPolls()).isEmpty();

        runtime.close();
    }

    @Test
    void highLevelWhenFlow_exactlyTwentyDayRange_createsPollAndPersistsMessageId() throws Exception {
        FlowRuntime runtime = createRuntime();

        List<String> upcoming = isoDates(runtime.pollService().listUpcomingUtcDates(30));
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(19);

        Poll poll = createPollThroughWhenFlow(runtime, "flow-user-exact-range", "9003", firstDate, lastDate, "95002");

        assertThat(poll.getDates()).hasSize(20);
        assertThat(poll.getMessageId()).isEqualTo("95002");
        assertThat(pollStore.findByMessageId("95002")).isPresent();

        runtime.close();
    }

    @Test
    void pollList_afterTwoPollsCreated_rendersNewestFirst() throws Exception {
        FlowRuntime runtime = createRuntime();

        Poll older = createPollThroughWhenFlow(runtime, "poll-list-user-old", "91001", day(2), day(3));
        clock.advance(Duration.ofMillis(2));
        Poll newer = createPollThroughWhenFlow(runtime, "poll-list-user-new", "91002", day(2), day(3));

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
        assertThat(pollStore.getChannelConfig("92011", ChannelConfigKeys.DEFAULT_ROLE)).contains("8888");

        ChatInputInteractionEvent showEvent = configDefaultRoleEvent(null, null, "config-user", "92011");
        runtime.slashEvents().tryEmitNext(showEvent);
        verify(showEvent.reply().withEphemeral(true), timeout(1000)).withContent("Default role: <@&8888>");

        ChatInputInteractionEvent clearEvent = configDefaultRoleEvent("clear", null, "config-user", "92011");
        runtime.slashEvents().tryEmitNext(clearEvent);
        verify(clearEvent.reply().withEphemeral(true), timeout(1000)).withContent("Default role cleared.");
        assertThat(pollStore.getChannelConfig("92011", ChannelConfigKeys.DEFAULT_ROLE)).isEmpty();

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
        assertThat(pollStore.getChannelConfig("92012", ChannelConfigKeys.REMINDERS_ENABLED)).contains("false");
        assertThat(pollStore.getChannelConfig("92012", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).contains("12");
        assertThat(pollStore.getChannelConfig("92012", ChannelConfigKeys.REMINDERS_START_TIME)).contains("08:00");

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
        assertThat(pollStore.getChannelConfig("92013", ChannelConfigKeys.READY_ENABLED)).contains("true");
        assertThat(pollStore.getChannelConfig("92013", ChannelConfigKeys.READY_DELAY_MS)).contains("300000");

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
        assertThat(pollStore.getChannelConfig("92014", ChannelConfigKeys.REMINDERS_START_TIME)).isEmpty();
        runtime.close();
    }

    @Test
    void configReady_setInvalidDelay_returnsValidationError() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent invalidDelay = configReadyEvent("set", true, "0", "config-user", "92015");
        runtime.slashEvents().tryEmitNext(invalidDelay);

        verify(invalidDelay.reply().withEphemeral(true), timeout(1000))
                .withContent("Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.");
        assertThat(pollStore.getChannelConfig("92015", ChannelConfigKeys.READY_DELAY_MS)).isEmpty();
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
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, sourceChannelId, day(2), day(3), oldMessageId);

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

        verify(repostEvent, timeout(1000)).editReply("Poll reposted.");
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

        Poll poll = createPollThroughWhenFlow(runtime, "poll-repost-owner", "93301", day(2), day(3), "93302");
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
        Poll poll = createPollThroughWhenFlow(runtime, "poll-repost-current", sourceChannelId, day(2), day(3), oldMessageId);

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

        verify(repostEvent, timeout(1000)).editReply("Poll reposted.");
        awaitPollLinkedToMessage(newMessageId);
        verify(oldMessage, timeout(1000)).delete();
        assertThat(pollStore.findByMessageId(newMessageId)).isPresent();
        assertThat(pollStore.findByMessageId(newMessageId).orElseThrow().getChannelId()).isEqualTo(currentChannelId);

        runtime.close();
    }

    @Test
    void pollRepost_whenDestinationIsNotTextSendable_repliesWithValidationError() throws Exception {
        FlowRuntime runtime = createRuntime();

        Poll poll = createPollThroughWhenFlow(runtime, "poll-repost-invalid-dest", "93321", day(2), day(3), "93322");
        ChatInputInteractionEvent repostEvent = pollRepostEventWithInvalidDestination(
                client,
                poll.getId(),
                "poll-repost-invalid-dest",
                "93321"
        );

        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent, timeout(1000)).editReply("Destination must be a text-sendable channel.");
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
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, sourceChannelId, day(2), day(3), oldMessageId);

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

        verify(repostEvent, timeout(1000)).editReply("Poll reposted.");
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
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, sourceChannelId, day(2), day(3), oldMessageId);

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

        verify(repostEvent, timeout(1000)).editReply("Poll reposted.");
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
            Poll poll = createPollThroughWhenFlow(runtime, creatorId, channelId, day(2), day(3), "93102");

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

            verify(reopenEvent, timeout(1000)).editReply("Poll reopened.");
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
        return createPollThroughWhenFlow(runtime, userId, channelId, FLOW_GUILD_ID, firstDate, lastDate, messageId);
    }

    private Poll createPollThroughWhenFlow(FlowRuntime runtime,
                                           String userId,
                                           String channelId,
                                           String guildId,
                                           String firstDate,
                                           String lastDate,
                                           String messageId) throws Exception {
        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, null));

        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, userId, firstDate);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        String postedMessageId = messageId != null
                ? messageId
                : String.valueOf(Integer.toUnsignedLong(Objects.hash(userId, channelId, firstDate, lastDate)));
        MessageCreateMono createMono = completedMessageCreateMono(postedMessageId);

        when(lastSelect.getCustomId()).thenReturn(afterFirst.last().getCustomId());
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of(lastDate));
        when(lastSelect.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(lastSelect.deleteReply()).thenReturn(Mono.empty());
        when(lastSelect.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of(guildId)));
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

        SetupMenus setup = startSetup(runtime, whenCommand("u-invalid-range", null, null));

        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, "u-invalid-range", day(3));

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(lastSelect.getCustomId()).thenReturn(afterFirst.last().getCustomId());
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn("u-invalid-range");
        when(lastSelect.getValues()).thenReturn(List.of(day(2)));
        runtime.selectEvents().tryEmitNext(lastSelect);

        verify(lastSelect.reply().withEphemeral(true), timeout(1000)).withContent("Last date must be on or after first date.");
        assertThat(pollStore.openPolls()).isEmpty();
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
            List<LocalDate> dates = dates("2026-07-01", "2026-07-02", "2026-07-03", "2026-07-04", "2026-07-05");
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
            List<LocalDate> dates = List.of(dayDate(2), dayDate(3), dayDate(4));
            Poll poll = createPollThroughWhenFlow(runtime, "creator", channelId, iso(dates.getFirst()), iso(dates.getLast()), "93002");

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
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), "__none__", userId));
            for (LocalDate date : dates) {
                assertThat(pollStore.findById(poll.getId()).orElseThrow().votersFor(date)).doesNotContain(userId);
            }
            assertThat(pollStore.findById(poll.getId()).orElseThrow().getNoneVoters()).contains(userId);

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
            List<LocalDate> dates = List.of(dayDate(2), dayDate(3));
            Poll poll = createPollThroughWhenFlow(runtime, creatorId, channelId, iso(dates.getFirst()), iso(dates.get(1)), "93012");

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
            assertThat(pollStore.findById(poll.getId()).orElseThrow().votersFor(dates.getFirst()))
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

        Poll poll = pollStore.createPoll("90101", "creator", dates("2026-08-01"), null);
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

        Poll poll = pollStore.createPoll("90102", "creator", dates("2026-08-02"), Set.of("30201"));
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

        Poll poll = pollStore.createPoll("90103", "creator", dates("2026-08-03"), null);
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
            Poll poll = createPollThroughWhenFlow(runtime, userId, channelId, day(2), day(4), "94002");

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
            Poll poll = createPollThroughWhenFlow(runtime, creatorId, channelId, day(2), day(3), "94012");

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
        Poll orphan = pollStore.createPoll("95001", "95011", dates("2026-10-21"), null);
        FlowRuntime runtime = createRuntime();

        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);
        runtime.readyEvents().tryEmitNext(readyEvent);

        awaitPollClosedState(orphan.getId(), true);
        runtime.close();
    }

    @Test
    void readyReconciliation_unknownMessageError_closesStalePoll() throws Exception {
        Poll stale = pollStore.createPoll("95002", "95012", dates("2026-10-22"), null);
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
        Poll poll = pollStore.createPoll("95004", "95014", dates("2026-10-23"), null);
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
        Poll poll = createPollThroughWhenFlow(runtime, "95031", "95032", day(2), day(2), "95033");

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
            Poll poll = createPollThroughWhenFlow(runtime, "95041", "95042", day(2), day(2), "95043");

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

            verify(reopen, timeout(1000)).editReply("Poll is already open. Poll message refreshed.");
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

        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, null));

        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, userId, day(2));

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono failedCreateMono = failedMessageCreateMono(new RuntimeException("message post denied"));
        when(lastSelect.getCustomId()).thenReturn(afterFirst.last().getCustomId());
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of(day(2)));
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
            Poll poll = createPollThroughWhenFlow(runtime, "96001", "96002", day(2), day(3), "96003");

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

            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), day(2), "96005"));
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), day(3), "96006"));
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
    void pollControls_toggle_whenDateIsNotADate_repliesRejected() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = createPollThroughWhenFlow(runtime, "97011", "97012", day(2), day(3), "97013");

        ButtonInteractionEvent garbledVote = voteEvent(poll.getId(), "not-a-date", "97014");
        runtime.buttonEvents().tryEmitNext(garbledVote);

        verify(garbledVote.reply().withEphemeral(true), timeout(1000))
                .withContent("Vote rejected. Poll may be closed or date invalid.");
        assertThat(pollStore.findById(poll.getId()).orElseThrow().voters()).isEmpty();
        runtime.close();
    }

    @Test
    void pollControls_toggle_whenDateIsInvalid_repliesRejected() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = createPollThroughWhenFlow(runtime, "97001", "97002", day(2), day(3), "97003");
        Poll before = pollStore.findById(poll.getId()).orElseThrow();

        ButtonInteractionEvent invalidDateVote = voteEvent(poll.getId(), "2026-12-31", "97004");
        runtime.buttonEvents().tryEmitNext(invalidDateVote);

        verify(invalidDateVote.reply().withEphemeral(true), timeout(1000))
                .withContent("Vote rejected. Poll may be closed or date invalid.");
        Poll after = pollStore.findById(poll.getId()).orElseThrow();
        assertThat(after.getDates()).allSatisfy(date -> assertThat(after.votersFor(date)).isEqualTo(before.votersFor(date)));
        assertThat(after.getNoneVoters()).isEqualTo(before.getNoneVoters());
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
        Poll poll = createPollThroughWhenFlow(runtime, "97021", "97022", day(2), day(2), "97023");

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
    void highLevelWhenFlow_firstDateNavigation_updatesPagedMenuWithoutCreatingPoll() {
        FlowRuntime runtime = createRuntime();
        String userId = "97041";

        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, null));
        SetupMenus paged = selectInFirstMenu(runtime, setup, userId, InteractionIds.NAV_FIRST_NEXT);

        assertThat(paged.first().getCustomId()).isNotEqualTo(setup.first().getCustomId());
        assertThat(paged.first().getOptions().getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        assertThat(paged.last().isDisabled()).isTrue();
        assertThat(pollStore.openPolls()).isEmpty();
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenSetupMessageHasLegacyMenuIds_repliesThatTheSetupExpired() {
        FlowRuntime runtime = createRuntime();

        for (String legacyId : List.of(InteractionIds.WHEN_FIRST, InteractionIds.WHEN_LAST)) {
            SelectMenuInteractionEvent select = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
            when(select.getCustomId()).thenReturn(legacyId);
            when(select.getInteraction().getUser().getId().asString()).thenReturn("97051");
            when(select.getValues()).thenReturn(List.of(day(2)));
            runtime.selectEvents().tryEmitNext(select);

            verify(select.reply().withEphemeral(true), timeout(1000)).withContent("This setup has expired. Run /when again.");
            verify(select, never()).edit();
            verify(select, never()).deferEdit();
        }
        assertThat(pollStore.openPolls()).isEmpty();
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenMenuIdWasTamperedWith_repliesThatTheSetupExpired() {
        FlowRuntime runtime = createRuntime();
        String userId = "97052";
        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, "777"));
        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, userId, day(2));

        List<String> tampered = List.of(
                afterFirst.first().getCustomId() + ":x",
                afterFirst.first().getCustomId().replace("777", "7x7"),
                afterFirst.last().getCustomId() + "0",
                afterFirst.last().getCustomId().substring(0, afterFirst.last().getCustomId().length() - 3),
                "when:last:777:9:" + day(2));
        for (String customId : tampered) {
            SelectMenuInteractionEvent select = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
            when(select.getCustomId()).thenReturn(customId);
            when(select.getInteraction().getUser().getId().asString()).thenReturn(userId);
            when(select.getValues()).thenReturn(List.of(day(3)));
            runtime.selectEvents().tryEmitNext(select);

            verify(select.reply().withEphemeral(true), timeout(1000)).withContent("This setup has expired. Run /when again.");
            verify(select, never()).edit();
            verify(select, never()).deferEdit();
        }
        assertThat(pollStore.openPolls()).isEmpty();
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenPollPostFails_rollsBackCreatedPoll() {
        FlowRuntime runtime = createRuntime();
        String userId = "97061";

        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, null));

        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, userId, day(2));

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono failedCreateMono = failedMessageCreateMono(new RuntimeException("message post denied"));
        when(lastSelect.getCustomId()).thenReturn(afterFirst.last().getCustomId());
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of(day(3)));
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
            Poll poll = createPollThroughWhenFlow(runtime, "97071", "97072", day(2), day(3), "97073");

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

            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), day(2), "bad-user-id"));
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
    void highLevelWhenFlow_lastSelect_whenSelectionIsEmpty_repliesWithValidation() {
        FlowRuntime runtime = createRuntime();
        String userId = "98011";

        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, null));

        String firstDate = iso(runtime.pollService().listUpcomingUtcDates(3).getFirst());
        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, userId, firstDate);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(lastSelect.getCustomId()).thenReturn(afterFirst.last().getCustomId());
        when(lastSelect.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(lastSelect.getValues()).thenReturn(List.of());
        runtime.selectEvents().tryEmitNext(lastSelect);

        verify(lastSelect.reply().withEphemeral(true), timeout(1000)).withContent("No selection received.");
        assertThat(pollStore.openPolls()).isEmpty();
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_deleteDeferredReplyFailure_stillPersistsPoll() {
        FlowRuntime runtime = createRuntime();
        String userId = "98021";
        String channelId = "98022";
        String firstDate = "2026-11-20";
        String messageId = "98023";

        SetupMenus setup = startSetup(runtime, whenCommand(userId, null, null));

        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, userId, firstDate);

        SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono createMono = completedMessageCreateMono(messageId);

        when(lastSelect.getCustomId()).thenReturn(afterFirst.last().getCustomId());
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
            pollStore.setChannelConfig(channelId, ChannelConfigKeys.DEFAULT_ROLE, roleId);

            runtime = createRuntime();

            SetupMenus setup = startSetup(runtime, whenCommand(creatorId, null, null));

            SetupMenus afterFirst = selectInFirstMenu(runtime, setup, creatorId, date);

            SelectMenuInteractionEvent lastSelect = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
            MessageChannel channel = mock(MessageChannel.class);
            InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
            MessageCreateMono createMono = completedMessageCreateMono(messageId);
            ArgumentCaptor<String> initialContentCaptor = ArgumentCaptor.forClass(String.class);

            when(lastSelect.getCustomId()).thenReturn(afterFirst.last().getCustomId());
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
            assertThat(pollStore.findById(poll.getId()).orElseThrow().votersFor(date(date)))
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
        List<String> dates = isoDates(runtime.pollService().listUpcomingUtcDates(8));
        String firstDateA = dates.get(1);
        String lastDateA = dates.get(2);
        String firstDateB = dates.get(3);
        String lastDateB = dates.get(4);

        SetupMenus setupA = startSetup(runtime, whenCommand("98101", null, null));

        SetupMenus setupB = startSetup(runtime, whenCommand("98102", null, null));

        SetupMenus afterFirstA = selectInFirstMenu(runtime, setupA, "98101", firstDateA);

        SetupMenus afterFirstB = selectInFirstMenu(runtime, setupB, "98102", firstDateB);

        SelectMenuInteractionEvent lastSelectA = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channelA = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferA = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono createA = completedMessageCreateMono("98103");
        when(lastSelectA.getCustomId()).thenReturn(afterFirstA.last().getCustomId());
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
        when(lastSelectB.getCustomId()).thenReturn(afterFirstB.last().getCustomId());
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
        assertThat(pollA.getDates()).containsExactly(date(firstDateA), date(lastDateA));
        assertThat(pollB.getCreatorId()).isEqualTo("98102");
        assertThat(pollB.getChannelId()).isEqualTo("98112");
        assertThat(pollB.getDates()).containsExactly(date(firstDateB), date(lastDateB));
        runtime.close();
    }

    @Test
    void pollVoting_rapidMixedTogglesFromManyPeople_preservesConsistentFinalSelections() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = createPollThroughWhenFlow(runtime, "98201", "98202", day(2), day(2), "98203");

        String date = day(2);
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98211"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98212"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98211"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98213"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98213"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98213"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98214"));
        runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), date, "98214"));

        Poll updated = pollStore.findById(poll.getId()).orElseThrow();
        assertThat(updated.votersFor(dayDate(2))).containsExactlyInAnyOrder("98212", "98213");
        assertThat(updated.voters()).containsExactlyInAnyOrder("98212", "98213");
        runtime.close();
    }

    // ---------------------------------------------------------------------------------------------
    // Polls belong to the guild they were created in
    // ---------------------------------------------------------------------------------------------

    /** Regression: the list used to show every open poll the bot knew about, whatever the server. */
    @Test
    void pollList_onlyShowsPollsOfTheGuildTheCommandWasUsedIn() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll ours = createPollThroughWhenFlow(runtime, "list-user-ours", "91011", FLOW_GUILD_ID, day(2), day(3), "91013");
        Poll theirs = createPollThroughWhenFlow(runtime, "list-user-theirs", "91012", "99002", day(2), day(3), "91014");

        ChatInputInteractionEvent event = pollListEvent();
        runtime.slashEvents().tryEmitNext(event);

        ArgumentCaptor<String> replyCaptor = ArgumentCaptor.forClass(String.class);
        verify(event.reply().withEphemeral(true), timeout(1000)).withContent(replyCaptor.capture());
        assertThat(replyCaptor.getValue()).contains("#" + ours.getId() + " in <#91011>");
        assertThat(replyCaptor.getValue()).doesNotContain(theirs.getId()).doesNotContain("91012");

        runtime.close();
    }

    @Test
    void pollRepost_whenPollBelongsToAnotherGuild_isUnknownHere() throws Exception {
        FlowRuntime runtime = createRuntime();
        String creatorId = "repost-foreign-creator";
        Poll foreign = pollStore.createPoll("93041", "99002", creatorId, List.of(dayDate(2)), null);
        MessageChannel destination = postableChannel("93042", "93043");

        ChatInputInteractionEvent repostEvent = pollRepostEvent(client, foreign.getId(), "93042", creatorId, "93044", destination);
        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent.reply().withEphemeral(true), timeout(1000)).withContent("Unknown poll id");
        verify(destination, never()).createMessage(anyString());
        runtime.close();
    }

    @Test
    void readyReconciliation_pollWithoutGuild_learnsItFromItsChannel() throws Exception {
        Poll legacy = pollStore.createPoll("95061", "95062", List.of(dayDate(2)), null);
        pollStore.setMessageAndChannel(legacy.getId(), "95061", "95063");
        GuildMessageChannel channel = guildChannel("95061", "99007");
        when(channel.getMessageById(Snowflake.of("95063"))).thenReturn(Mono.just(mock(Message.class)));

        FlowRuntime runtime = createRuntime();
        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);
        runtime.readyEvents().tryEmitNext(readyEvent);

        Poll reconciled = pollStore.findById(legacy.getId()).orElseThrow();
        assertThat(reconciled.getGuildId()).isEqualTo("99007");
        assertThat(reconciled.isClosed()).isFalse();
        runtime.close();
    }

    @Test
    void readyReconciliation_pollThatKnowsItsGuild_keepsIt() throws Exception {
        Poll poll = pollStore.createPoll("95071", "99008", "95072", List.of(dayDate(2)), null);
        pollStore.setMessageAndChannel(poll.getId(), "95071", "95073");
        GuildMessageChannel channel = guildChannel("95071", "99009");
        when(channel.getMessageById(Snowflake.of("95073"))).thenReturn(Mono.just(mock(Message.class)));

        FlowRuntime runtime = createRuntime();
        ReadyEvent readyEvent = mock(ReadyEvent.class);
        when(readyEvent.getClient()).thenReturn(client);
        runtime.readyEvents().tryEmitNext(readyEvent);

        assertThat(pollStore.findById(poll.getId()).orElseThrow().getGuildId()).isEqualTo("99008");
        runtime.close();
    }

    // ---------------------------------------------------------------------------------------------
    // Reposting only goes where the requester could have posted
    // ---------------------------------------------------------------------------------------------

    @Test
    void pollRepost_whenRequesterMaySendInDestination_repostsThere() throws Exception {
        FlowRuntime runtime = createRuntime();
        String creatorId = "repost-allowed-creator";
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, "93051", day(2), day(3), "93053");
        GuildMessageChannel destination = repostDestination("93052", FLOW_GUILD_ID, "93054",
                PermissionSet.of(Permission.VIEW_CHANNEL, Permission.SEND_MESSAGES));

        ChatInputInteractionEvent repostEvent = pollRepostEvent(client, poll.getId(), "93052", creatorId, "93051", destination);
        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent, timeout(1000)).editReply("Poll reposted.");
        awaitPollLinkedToMessage("93054");
        assertThat(pollStore.findById(poll.getId()).orElseThrow().getChannelId()).isEqualTo("93052");
        runtime.close();
    }

    /** Regression: a poll creator could make the bot post, mentions and all, in a read-only channel. */
    @Test
    void pollRepost_whenRequesterCannotSendMessagesInDestination_isRefused() throws Exception {
        FlowRuntime runtime = createRuntime();
        String creatorId = "repost-readonly-creator";
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, "93061", day(2), day(3), "93063");
        GuildMessageChannel announcements = repostDestination("93062", FLOW_GUILD_ID, "93064",
                PermissionSet.of(Permission.VIEW_CHANNEL));

        ChatInputInteractionEvent repostEvent = pollRepostEvent(client, poll.getId(), "93062", creatorId, "93061", announcements);
        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent, timeout(1000)).editReply("You need permission to send messages in the destination channel.");
        verify(announcements, never()).createMessage(anyString());
        assertThat(pollStore.findById(poll.getId()).orElseThrow().getMessageId()).isEqualTo("93063");
        runtime.close();
    }

    @Test
    void pollRepost_whenRequesterCannotSeeDestination_isRefused() throws Exception {
        FlowRuntime runtime = createRuntime();
        String creatorId = "repost-hidden-creator";
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, "93071", day(2), day(3), "93073");
        GuildMessageChannel hidden = repostDestination("93072", FLOW_GUILD_ID, "93074",
                PermissionSet.of(Permission.SEND_MESSAGES));

        ChatInputInteractionEvent repostEvent = pollRepostEvent(client, poll.getId(), "93072", creatorId, "93071", hidden);
        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent, timeout(1000)).editReply("You need permission to send messages in the destination channel.");
        verify(hidden, never()).createMessage(anyString());
        runtime.close();
    }

    @Test
    void pollRepost_whenDestinationBelongsToAnotherGuild_isRefused() throws Exception {
        FlowRuntime runtime = createRuntime();
        String creatorId = "repost-elsewhere-creator";
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, "93081", day(2), day(3), "93083");
        GuildMessageChannel elsewhere = repostDestination("93082", "99002", "93084",
                PermissionSet.of(Permission.VIEW_CHANNEL, Permission.SEND_MESSAGES));

        ChatInputInteractionEvent repostEvent = pollRepostEvent(client, poll.getId(), "93082", creatorId, "93081", elsewhere);
        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent, timeout(1000)).editReply("You need permission to send messages in the destination channel.");
        verify(elsewhere, never()).createMessage(anyString());
        runtime.close();
    }

    // ---------------------------------------------------------------------------------------------
    // The hourly sweep: expiry first, then reminders
    // ---------------------------------------------------------------------------------------------

    /** Regression: polls never expired, so their non-responders were reminded for ever. */
    @Test
    void hourlySweep_pollWhoseDatesHaveAllPassed_isClosedAndNobodyIsReminded() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = pollStore.createPoll("96011", FLOW_GUILD_ID, "96012", List.of(dayDate(0), dayDate(1)), null);
        pollStore.setMessageAndChannel(poll.getId(), "96011", "96013");
        pollStore.setReminderMessageId(poll.getId(), "96014");
        clock.advance(Duration.ofDays(3));

        GuildMessageChannel channel = guildChannel("96011", FLOW_GUILD_ID, member("96015", Set.of()));
        MessageEditMono pollMessageEdit = editableMessage(channel, "96013");
        Message reminder = deletableMessage(channel, "96014");

        runtime.context().getBean(ReminderScheduler.class).runSweep();

        awaitPollClosedState(poll.getId(), true);
        verify(pollMessageEdit, timeout(1000)).withContentOrNull(contains("Poll (closed)"));
        verify(reminder, timeout(1000)).delete();
        verify(channel, never()).createMessage(anyString());
        assertThat(pollStore.findById(poll.getId()).orElseThrow().getReminderMessageId()).isNull();
        runtime.close();
    }

    @Test
    void hourlySweep_pollWithUpcomingDates_staysOpenAndRemindsWhoHasNotAnswered() throws Exception {
        FlowRuntime runtime = createRuntime();
        // Its first date has passed, but there is still a date left to answer for.
        Poll poll = pollStore.createPoll("96021", FLOW_GUILD_ID, "96022", List.of(dayDate(0), dayDate(2)), null);
        clock.advance(Duration.ofDays(1));

        GuildMessageChannel channel = guildChannel("96021", FLOW_GUILD_ID, member("96023", Set.of()));
        MessageCreateMono reminderMono = completedMessageCreateMono("96024");
        when(channel.createMessage(anyString())).thenReturn(reminderMono);

        runtime.context().getBean(ReminderScheduler.class).runSweep();

        verify(channel, timeout(1000)).createMessage(contains("<@96023>"));
        Poll reminded = pollStore.findById(poll.getId()).orElseThrow();
        assertThat(reminded.isClosed()).isFalse();
        assertThat(reminded.getReminderMessageId()).isEqualTo("96024");
        assertThat(reminded.getLastRemindedAt()).isEqualTo(clock.millis());

        // The reminder is remembered on the poll, so the next sweep an hour later stays quiet.
        clock.advance(Duration.ofHours(1));
        runtime.context().getBean(ReminderScheduler.class).runSweep();
        verify(channel, times(1)).createMessage(anyString());
        runtime.close();
    }

    /** Regression: a poll posted at 13:59 used to get its first "please respond" at 14:00. */
    @Test
    void hourlySweep_pollCreatedMomentsAgo_isNotRemindedYet() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = pollStore.createPoll("96031", FLOW_GUILD_ID, "96032", List.of(dayDate(5)), null);
        GuildMessageChannel channel = guildChannel("96031", FLOW_GUILD_ID, member("96033", Set.of()));
        MessageCreateMono reminderMono = completedMessageCreateMono("96034");
        when(channel.createMessage(anyString())).thenReturn(reminderMono);

        runtime.context().getBean(ReminderScheduler.class).runSweep();

        verify(channel, never()).createMessage(anyString());
        assertThat(pollStore.findById(poll.getId()).orElseThrow().getLastRemindedAt()).isNull();

        // An admin asking for a reminder right now is a different matter.
        runtime.slashEvents().tryEmitNext(remindNowEvent("96031", "96035", FLOW_GUILD_ID));
        verify(channel, timeout(1000)).createMessage(contains("<@96033>"));
        runtime.close();
    }

    /** The cooldown is measured from the poll's creation: still quiet just before five minutes, reminded after. */
    @Test
    void hourlySweep_newPollCooldown_endsFiveMinutesAfterCreation() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = pollStore.createPoll("96051", FLOW_GUILD_ID, "96052", List.of(dayDate(5)), null);
        GuildMessageChannel channel = guildChannel("96051", FLOW_GUILD_ID, member("96053", Set.of()));
        MessageCreateMono reminderMono = completedMessageCreateMono("96054");
        when(channel.createMessage(anyString())).thenReturn(reminderMono);
        ReminderScheduler sweeps = runtime.context().getBean(ReminderScheduler.class);

        clock.advance(Duration.ofMinutes(5).minusSeconds(1));
        sweeps.runSweep();
        verify(channel, never()).createMessage(anyString());
        assertThat(pollStore.findById(poll.getId()).orElseThrow().getLastRemindedAt()).isNull();

        clock.advance(Duration.ofSeconds(1));
        sweeps.runSweep();
        verify(channel, timeout(1000)).createMessage(contains("<@96053>"));
        assertThat(pollStore.findById(poll.getId()).orElseThrow().getLastRemindedAt()).isEqualTo(clock.millis());
        runtime.close();
    }

    @Test
    void hourlySweep_pollOnItsLastDate_staysOpenAndIsClosedOnceTheNextUtcDayBegins() throws Exception {
        FlowRuntime runtime = createRuntime();
        clock.set(Instant.parse("2026-04-20T09:00:00Z"));
        Poll poll = pollStore.createPoll("96061", FLOW_GUILD_ID, "96062", List.of(dayDate(0)), null);
        pollStore.setMessageAndChannel(poll.getId(), "96061", "96063");
        GuildMessageChannel channel = guildChannel("96061", FLOW_GUILD_ID);
        MessageEditMono pollMessageEdit = editableMessage(channel, "96063");
        ReminderScheduler sweeps = runtime.context().getBean(ReminderScheduler.class);

        clock.set(Instant.parse("2026-04-20T23:00:00Z"));
        sweeps.runSweep();
        assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isFalse();

        clock.set(Instant.parse("2026-04-21T00:00:00Z"));
        sweeps.runSweep();
        awaitPollClosedState(poll.getId(), true);
        verify(pollMessageEdit, timeout(1000)).withContentOrNull(contains("Poll (closed)"));
        runtime.close();
    }

    /** Slots are anchored at the start time, so a 24 hour interval starting at 18:00 means 18:00 every day. */
    @Test
    void hourlySweep_withStartTime_remindsOncePerSlotAtTheStartTime() throws Exception {
        FlowRuntime runtime = createRuntime();
        clock.set(Instant.parse("2026-04-20T09:00:00Z"));
        ChatInputInteractionEvent configure = configRemindersEvent("set", null, 24L, "18:00", "96071", "96072");
        runtime.slashEvents().tryEmitNext(configure);
        verify(configure.reply().withEphemeral(true), timeout(1000)).withContent("Reminders config updated.");
        Poll poll = pollStore.createPoll("96072", FLOW_GUILD_ID, "96073", List.of(dayDate(5)), null);
        GuildMessageChannel channel = guildChannel("96072", FLOW_GUILD_ID, member("96074", Set.of()));
        MessageCreateMono reminderMono = completedMessageCreateMono("96075");
        when(channel.createMessage(anyString())).thenReturn(reminderMono);
        ReminderScheduler sweeps = runtime.context().getBean(ReminderScheduler.class);

        clock.set(Instant.parse("2026-04-20T17:00:00Z"));
        sweeps.runSweep();
        verify(channel, never()).createMessage(anyString());

        clock.set(Instant.parse("2026-04-20T18:00:00Z"));
        sweeps.runSweep();
        verify(channel, timeout(1000).times(1)).createMessage(contains("<@96074>"));
        assertThat(pollStore.findById(poll.getId()).orElseThrow().getLastRemindedAt()).isEqualTo(clock.millis());

        clock.set(Instant.parse("2026-04-20T18:30:00Z"));
        sweeps.runSweep();
        verify(channel, times(1)).createMessage(anyString());

        clock.set(Instant.parse("2026-04-21T18:00:00Z"));
        sweeps.runSweep();
        verify(channel, timeout(1000).times(2)).createMessage(contains("<@96074>"));
        runtime.close();
    }

    /**
     * Regression: settings used to be looked up by guild and channel, and a failed guild lookup fell
     * back to the defaults - which sent reminders in channels that had switched them off.
     */
    @Test
    void hourlySweep_whenGuildLookupFails_stillHonoursDisabledReminders() throws Exception {
        FlowRuntime runtime = createRuntime();
        ChatInputInteractionEvent disable = configRemindersEvent("set", false, null, null, "96041", "96042");
        runtime.slashEvents().tryEmitNext(disable);
        verify(disable.reply().withEphemeral(true), timeout(1000)).withContent("Reminders config updated.");

        Poll poll = pollStore.createPoll("96042", FLOW_GUILD_ID, "96043", List.of(dayDate(5)), null);
        clock.advance(Duration.ofDays(2));
        GuildMessageChannel channel = guildChannel("96042", FLOW_GUILD_ID, member("96044", Set.of()));
        MessageCreateMono reminderMono = completedMessageCreateMono("96045");
        when(channel.getGuild()).thenReturn(Mono.error(new RuntimeException("503 from Discord")));
        when(channel.createMessage(anyString())).thenReturn(reminderMono);

        runtime.context().getBean(ReminderScheduler.class).runSweep();

        verify(channel, never()).createMessage(anyString());
        runtime.close();
    }

    // ---------------------------------------------------------------------------------------------
    // The poll message does not depend on the member list
    // ---------------------------------------------------------------------------------------------

    /** Regression: a failed member lookup aborted the whole refresh, so the vote never showed up. */
    @Test
    void pollVoting_whenMemberListCannotBeLoaded_stillRefreshesThePollMessage() throws Exception {
        withImmediatePollRefresh(() -> {
            FlowRuntime runtime = createRuntime();
            Poll poll = pollStore.createPoll("92031", FLOW_GUILD_ID, "92032", List.of(dayDate(5)), null);
            pollStore.setMessageAndChannel(poll.getId(), "92031", "92033");
            GuildMessageChannel channel = guildChannel("92031", FLOW_GUILD_ID);
            when(channel.getMembers()).thenReturn(Flux.error(new RuntimeException("member chunk timed out")));
            MessageEditMono pollMessageEdit = editableMessage(channel, "92033");

            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), day(5), "92034"));

            verify(pollMessageEdit, timeout(1500)).withContentOrNull(contains("<@92034>"));
            assertThat(pollStore.findById(poll.getId()).orElseThrow().voters()).containsExactly("92034");
            runtime.close();
        });
    }

    @Test
    void highLevelWhenFlow_whenMemberListCannotBeLoaded_stillPostsThePoll() throws Exception {
        FlowRuntime runtime = createRuntime();
        GuildMessageChannel channel = guildChannel("97101", FLOW_GUILD_ID);
        when(channel.getMembers()).thenReturn(Flux.error(new RuntimeException("member chunk timed out")));

        Poll poll = createPollThroughWhenFlow(runtime, "97102", "97101", day(2), day(3), "97103");

        assertThat(poll.getMessageId()).isEqualTo("97103");
        assertThat(poll.getGuildId()).isEqualTo(FLOW_GUILD_ID);
        runtime.close();
    }

    // ---------------------------------------------------------------------------------------------
    // /config applies all of its options or none
    // ---------------------------------------------------------------------------------------------

    /** Regression: the valid options were saved before the invalid one was rejected. */
    @Test
    void configReminders_whenOneOptionIsInvalid_appliesNoneOfThem() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent rejected = configRemindersEvent("set", false, 6L, "08:30", "config-user", "92021");
        runtime.slashEvents().tryEmitNext(rejected);

        verify(rejected.reply().withEphemeral(true), timeout(1000))
                .withContent("Invalid start_time. Use HH:mm with minutes at 00, or clear.");
        assertThat(pollStore.getChannelConfig("92021", ChannelConfigKeys.REMINDERS_ENABLED)).isEmpty();
        assertThat(pollStore.getChannelConfig("92021", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).isEmpty();
        runtime.close();
    }

    @Test
    void configReady_whenDelayIsInvalid_doesNotApplyTheEnabledFlag() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent rejected = configReadyEvent("set", false, "soon", "config-user", "92022");
        runtime.slashEvents().tryEmitNext(rejected);

        verify(rejected.reply().withEphemeral(true), timeout(1000))
                .withContent("Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.");
        assertThat(pollStore.getChannelConfig("92022", ChannelConfigKeys.READY_ENABLED)).isEmpty();
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_twoSetupsBySameUserInSameChannel_stayIndependentWhenFinishedInOrder() throws Exception {
        assertTwoParallelSetupsStayIndependent(true);
    }

    @Test
    void highLevelWhenFlow_twoSetupsBySameUserInSameChannel_stayIndependentWhenFinishedInReverseOrder() throws Exception {
        assertTwoParallelSetupsStayIndependent(false);
    }

    private void assertTwoParallelSetupsStayIndependent(boolean finishFirstSetupFirst) throws Exception {
        FlowRuntime runtime = createRuntime();
        String userId = "98201";
        String channelId = "98202";

        SetupMenus setupA = startSetup(runtime, whenCommand(userId, FLOW_GUILD_ID, "111", false));
        SetupMenus setupB = startSetup(runtime, whenCommand(userId, FLOW_GUILD_ID, "222", true));
        SetupMenus pickedA = selectInFirstMenu(runtime, setupA, userId, day(2));
        String firstB = setupB.first().getOptions().getFirst().getValue();
        SetupMenus pickedB = selectInFirstMenu(runtime, setupB, userId, firstB);
        String lastB = pickedB.last().getOptions().get(2).getValue();

        MessageChannel channelForA = postableChannel(channelId, "98203");
        MessageChannel channelForB = postableChannel(channelId, "98204");
        SelectMenuInteractionEvent finishA = lastDateSelect(pickedA, userId, FLOW_GUILD_ID, day(4), channelForA);
        SelectMenuInteractionEvent finishB = lastDateSelect(pickedB, userId, FLOW_GUILD_ID, lastB, channelForB);
        runtime.selectEvents().tryEmitNext(finishFirstSetupFirst ? finishA : finishB);
        runtime.selectEvents().tryEmitNext(finishFirstSetupFirst ? finishB : finishA);

        awaitPollLinkedToMessage("98203");
        awaitPollLinkedToMessage("98204");
        Poll pollA = pollStore.findByMessageId("98203").orElseThrow();
        Poll pollB = pollStore.findByMessageId("98204").orElseThrow();
        assertThat(pollA.getRoleIds()).containsExactly("111");
        assertThat(pollA.getDates()).containsExactly(dayDate(2), dayDate(3), dayDate(4));
        assertThat(pollB.getRoleIds()).containsExactly("222");
        assertThat(pollB.getDates()).hasSize(3).allSatisfy(date -> assertThat(DateUtil.isWeekend(date)).isTrue());
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_weekendsOnly_isCarriedThroughPagingAndSelectionToTheCreatedPoll() throws Exception {
        FlowRuntime runtime = createRuntime();
        String userId = "98211";

        SetupMenus setup = startSetup(runtime, whenCommand(userId, FLOW_GUILD_ID, null, true));
        SetupMenus nextPage = selectInFirstMenu(runtime, setup, userId, InteractionIds.NAV_FIRST_NEXT);
        List<String> offered = nextPage.first().getOptions().stream().map(SelectMenu.Option::getValue)
                .filter(value -> !value.startsWith("__nav")).toList();
        assertThat(offered).isNotEmpty().allSatisfy(offeredDate -> assertThat(DateUtil.isWeekend(date(offeredDate))).isTrue());

        SetupMenus picked = selectInFirstMenu(runtime, nextPage, userId, offered.getFirst());
        assertThat(picked.last().getOptions()).extracting(SelectMenu.Option::getValue)
                .allSatisfy(lastOption -> assertThat(DateUtil.isWeekend(date(lastOption))).isTrue());
        String lastDate = picked.last().getOptions().get(3).getValue();

        MessageChannel channel = postableChannel("98212", "98213");
        runtime.selectEvents().tryEmitNext(lastDateSelect(picked, userId, FLOW_GUILD_ID, lastDate, channel));

        awaitPollLinkedToMessage("98213");
        Poll poll = pollStore.findByMessageId("98213").orElseThrow();
        assertThat(poll.getDates()).hasSize(4).startsWith(date(offered.getFirst())).endsWith(date(lastDate))
                .allSatisfy(date -> assertThat(DateUtil.isWeekend(date)).isTrue());
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenExplicitRoleIsGiven_theChannelDefaultRoleDoesNotOverrideIt() throws Exception {
        String channelId = "98222";
        pollStore.setChannelConfig(channelId, ChannelConfigKeys.DEFAULT_ROLE, "888");
        FlowRuntime runtime = createRuntime();
        String userId = "98221";

        SetupMenus setup = startSetup(runtime, whenCommand(userId, FLOW_GUILD_ID, "777"));
        SetupMenus picked = selectInFirstMenu(runtime, setup, userId, day(2));
        runtime.selectEvents().tryEmitNext(lastDateSelect(picked, userId, FLOW_GUILD_ID, day(3), postableChannel(channelId, "98223")));

        awaitPollLinkedToMessage("98223");
        assertThat(pollStore.findByMessageId("98223").orElseThrow().getRoleIds()).containsExactly("777");
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenNoRoleIsGivenAndNoDefaultExists_createsPollWithoutRole() throws Exception {
        FlowRuntime runtime = createRuntime();
        String userId = "98231";

        SetupMenus setup = startSetup(runtime, whenCommand(userId, FLOW_GUILD_ID, null));
        SetupMenus picked = selectInFirstMenu(runtime, setup, userId, day(2));
        runtime.selectEvents().tryEmitNext(lastDateSelect(picked, userId, FLOW_GUILD_ID, day(3), postableChannel("98232", "98233")));

        awaitPollLinkedToMessage("98233");
        assertThat(pollStore.findByMessageId("98233").orElseThrow().getRoleIds()).isEmpty();
        runtime.close();
    }

    // ---------------------------------------------------------------------------------------------
    // Known issues. Each test states the behaviour the bot should have and fails today; remove the
    // @Disabled together with the fix.
    // ---------------------------------------------------------------------------------------------

    @Test
    @Disabled("Known issue: a failed vote replies with the raw exception message from the store")
    void pollControls_toggle_whenStoreFails_doesNotShowInternalErrorDetailsToTheUser() throws Exception {
        FlowRuntime runtime = createRuntime();
        Poll poll = pollStore.createPoll("98011", "98012", List.of(dayDate(5)), null);
        pollStore.close();

        ButtonInteractionEvent vote = voteEvent(poll.getId(), day(5), "98013");
        InteractionApplicationCommandCallbackReplyMono replyMono = mock(InteractionApplicationCommandCallbackReplyMono.class);
        when(vote.reply()).thenReturn(replyMono);
        when(replyMono.withEphemeral(true)).thenReturn(replyMono);
        when(replyMono.withContent(anyString())).thenReturn(replyMono);
        runtime.buttonEvents().tryEmitNext(vote);

        ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
        verify(replyMono, timeout(1000)).withContent(contentCaptor.capture());
        assertThat(contentCaptor.getValue())
                .doesNotContainIgnoringCase("database")
                .doesNotContainIgnoringCase("sql")
                .doesNotContainIgnoringCase("connection");
        runtime.close();
    }

    @Test
    @Timeout(15)
    void highLevelWhenFlow_whenSetupIsCompletedAfterARestart_keepsTheRoleAndTheWeekendsOnlyChoice() {
        FlowRuntime beforeRestart = createRuntime();
        String userId = "98021";

        SetupMenus setup = startSetup(beforeRestart, whenCommand(userId, FLOW_GUILD_ID, "777", true));
        String firstDate = setup.first().getOptions().getFirst().getValue();
        SetupMenus afterFirst = selectInFirstMenu(beforeRestart, setup, userId, firstDate);
        String lastDate = afterFirst.last().getOptions().get(2).getValue();
        beforeRestart.close();

        // The menus on screen are all that is left of the setup; the new process has never seen it.
        FlowRuntime afterRestart = restartRuntime();
        MessageChannel channel = postableChannel("98022", "98023");
        afterRestart.selectEvents().tryEmitNext(lastDateSelect(afterFirst, userId, FLOW_GUILD_ID, lastDate, channel));

        verify(channel, timeout(1000)).createMessage(startsWith("<@&777>\nPoll\n"));
        Poll poll = pollStore.findByMessageId("98023").orElseThrow();
        assertThat(poll.getRoleIds()).containsExactly("777");
        assertThat(poll.getDates()).hasSize(3).allSatisfy(date -> assertThat(DateUtil.isWeekend(date)).isTrue());
        afterRestart.close();
    }

    @Test
    @Disabled("Known issue: closing a poll by hand leaves its \"please respond\" reminder in the channel")
    @SuppressWarnings("unchecked")
    void pollControls_closePoll_removesItsOutstandingReminderMessage() throws Exception {
        FlowRuntime runtime = createRuntime();
        String creatorId = "98031";
        Poll poll = pollStore.createPoll("98032", FLOW_GUILD_ID, creatorId, List.of(dayDate(5)), null);
        pollStore.setMessageAndChannel(poll.getId(), "98032", "98033");
        pollStore.setReminderMessageId(poll.getId(), "98034");
        GuildMessageChannel channel = guildChannel("98032", FLOW_GUILD_ID);
        Message reminder = deletableMessage(channel, "98034");

        ButtonInteractionEvent closeEvent = closeButtonEvent(poll.getId(), creatorId, PermissionSet.none());
        InteractionCallbackSpecDeferEditMono closeDeferMono = mock(InteractionCallbackSpecDeferEditMono.class);
        when(closeEvent.deferEdit()).thenReturn(closeDeferMono);
        when(closeDeferMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        runtime.buttonEvents().tryEmitNext(closeEvent);

        assertThat(pollStore.findById(poll.getId()).orElseThrow().isClosed()).isTrue();
        verify(reminder, timeout(1000)).delete();
        runtime.close();
    }

    @Test
    @Disabled("Known issue: when the poll message cannot be posted the user is left with the setup menus and no explanation")
    void highLevelWhenFlow_whenPollPostFails_tellsTheUser() {
        FlowRuntime runtime = createRuntime();
        String userId = "98041";
        SetupMenus setup = startSetup(runtime, whenCommand(userId, FLOW_GUILD_ID, null));
        SetupMenus afterFirst = selectInFirstMenu(runtime, setup, userId, day(2));

        MessageChannel channel = mock(MessageChannel.class);
        MessageCreateMono denied = failedMessageCreateMono(new RuntimeException("Missing Permissions"));
        when(channel.getId()).thenReturn(Snowflake.of("98042"));
        when(channel.createMessage(anyString())).thenReturn(denied);
        SelectMenuInteractionEvent lastSelect = lastDateSelect(afterFirst, userId, FLOW_GUILD_ID, day(3), channel);
        runtime.selectEvents().tryEmitNext(lastSelect);

        assertThat(pollStore.openPolls()).isEmpty();
        // Editing the setup reply or sending a follow-up would both do.
        assertThat(mockingDetails(lastSelect).getInvocations())
                .extracting(invocation -> invocation.getMethod().getName())
                .containsAnyOf("editReply", "createFollowup", "reply");
        runtime.close();
    }

    @Test
    @Disabled("Known issue: /when works in a direct message, where the resulting poll can never refresh or remind")
    void highLevelWhenFlow_inADirectMessage_isRefused() {
        FlowRuntime runtime = createRuntime();

        ChatInputInteractionEvent slashWhen = whenCommand("98051", null, null);
        runtime.slashEvents().tryEmitNext(slashWhen);

        verify(slashWhen.reply().withEphemeral(true), never()).withContent("Select a date range");
        runtime.close();
    }

    @Test
    @Disabled("Known issue: a poll scoped to @everyone (role id = guild id) matches no member, so nobody is reminded")
    void remindNow_pollScopedToTheEveryoneRole_mentionsEveryChannelMember() throws Exception {
        FlowRuntime runtime = createRuntime();
        String guildId = "99061";
        pollStore.createPoll("98061", guildId, "98062", List.of(dayDate(5)), Set.of(guildId));
        // Members never list @everyone among their roles.
        Member everyoneOnly = member("98063", Set.of());
        when(everyoneOnly.getGuildId()).thenReturn(Snowflake.of(guildId));
        GuildMessageChannel channel = guildChannel("98061", guildId, everyoneOnly);
        MessageCreateMono reminderMono = completedMessageCreateMono("98064");
        when(channel.createMessage(anyString())).thenReturn(reminderMono);

        runtime.slashEvents().tryEmitNext(remindNowEvent("98061", "98062", guildId));

        verify(channel, timeout(1000)).createMessage(contains("<@98063>"));
        runtime.close();
    }

    @Test
    @Timeout(15)
    @Disabled("Known issue: an \"everyone has responded\" notification waiting out its quiet period is lost on restart")
    void readyNotification_armedBeforeARestart_isStillSentAfterwards() throws Exception {
        withImmediatePollRefresh(() -> {
            pollStore.setChannelConfig("98071", ChannelConfigKeys.READY_DELAY_MS, "1500");
            Poll poll = pollStore.createPoll("98071", FLOW_GUILD_ID, "98072", List.of(dayDate(5)), null);
            pollStore.setMessageAndChannel(poll.getId(), "98071", "98073");
            GuildMessageChannel channel = guildChannel("98071", FLOW_GUILD_ID, member("98074", Set.of()));
            editableMessage(channel, "98073");
            MessageCreateMono allSet = completedMessageCreateMono("98075");
            when(allSet.then()).thenReturn(Mono.empty());
            when(channel.createMessage(startsWith("All set"))).thenReturn(allSet);

            FlowRuntime beforeRestart = createRuntime();
            // The only eligible member answers, which arms the notification.
            beforeRestart.buttonEvents().tryEmitNext(voteEvent(poll.getId(), day(5), "98074"));
            beforeRestart.close();

            FlowRuntime afterRestart = restartRuntime();
            ReadyEvent readyEvent = mock(ReadyEvent.class);
            when(readyEvent.getClient()).thenReturn(client);
            afterRestart.readyEvents().tryEmitNext(readyEvent);

            verify(channel, timeout(5000)).createMessage(startsWith("All set"));
            afterRestart.close();
        });
    }

    /** A new process: a fresh application context listening to its own gateway connection. */
    private FlowRuntime restartRuntime() {
        readyEvents = Sinks.many().multicast().onBackpressureBuffer();
        slashEvents = Sinks.many().multicast().onBackpressureBuffer();
        selectEvents = Sinks.many().multicast().onBackpressureBuffer();
        buttonEvents = Sinks.many().multicast().onBackpressureBuffer();
        messageEvents = Sinks.many().multicast().onBackpressureBuffer();
        wireGatewayEvents();
        return createRuntime();
    }

    @Test
    @Timeout(15)
    @Disabled("Known issue: a notification already waiting out its quiet period is sent even if ready notifications get disabled meanwhile")
    void readyNotification_disabledDuringItsQuietPeriod_isNotSent() throws Exception {
        withImmediatePollRefresh(() -> {
            pollStore.setChannelConfig("98081", ChannelConfigKeys.READY_DELAY_MS, "1500");
            Poll poll = pollStore.createPoll("98081", FLOW_GUILD_ID, "98082", List.of(dayDate(5)), null);
            pollStore.setMessageAndChannel(poll.getId(), "98081", "98083");
            GuildMessageChannel channel = guildChannel("98081", FLOW_GUILD_ID, member("98084", Set.of()));
            editableMessage(channel, "98083");
            MessageCreateMono allSet = completedMessageCreateMono("98085");
            when(allSet.then()).thenReturn(Mono.empty());
            when(channel.createMessage(startsWith("All set"))).thenReturn(allSet);

            FlowRuntime runtime = createRuntime();
            runtime.buttonEvents().tryEmitNext(voteEvent(poll.getId(), day(5), "98084"));

            ChatInputInteractionEvent disable = configReadyEvent("set", false, null, "98082", "98081");
            runtime.slashEvents().tryEmitNext(disable);
            verify(disable.reply().withEphemeral(true), timeout(1000)).withContent("Ready config updated.");

            Thread.sleep(3000);
            verify(channel, never()).createMessage(startsWith("All set"));
            runtime.close();
        });
    }

    @Test
    @Disabled("Known issue: when a reminder needs several messages only the first is tracked, so the rest are never cleaned up")
    void remindNow_reminderThatNeededSeveralMessages_isRemovedCompletelyByTheNextReminder() throws Exception {
        FlowRuntime runtime = createRuntime();
        pollStore.createPoll("98091", FLOW_GUILD_ID, "98092", List.of(dayDate(5)), null);

        Member[] members = new Member[200];
        for (int i = 0; i < members.length; i++) {
            members[i] = member(Long.toString(1_000_000_000_000_000_000L + i), Set.of());
        }
        GuildMessageChannel channel = guildChannel("98091", FLOW_GUILD_ID, members);
        MessageCreateMono first1 = completedMessageCreateMono("98101");
        MessageCreateMono first2 = completedMessageCreateMono("98102");
        MessageCreateMono first3 = completedMessageCreateMono("98103");
        MessageCreateMono second1 = completedMessageCreateMono("98201");
        MessageCreateMono second2 = completedMessageCreateMono("98202");
        MessageCreateMono second3 = completedMessageCreateMono("98203");
        when(channel.createMessage(anyString())).thenReturn(first1, first2, first3, second1, second2, second3);
        Message tracked = deletableMessage(channel, "98101");
        Message untrackedA = deletableMessage(channel, "98102");
        Message untrackedB = deletableMessage(channel, "98103");

        runtime.slashEvents().tryEmitNext(remindNowEvent("98091", "98092", FLOW_GUILD_ID));
        verify(channel, timeout(1000).times(3)).createMessage(anyString());
        runtime.slashEvents().tryEmitNext(remindNowEvent("98091", "98092", FLOW_GUILD_ID));
        verify(channel, timeout(1000).times(6)).createMessage(anyString());

        verify(tracked).delete();
        verify(untrackedA).delete();
        verify(untrackedB).delete();
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_firstDateNavigation_afterAFirstDateWasPicked_keepsLastDateMenuUsable() {
        FlowRuntime runtime = createRuntime();
        String userId = "98111";
        SetupMenus setup = startSetup(runtime, whenCommand(userId, FLOW_GUILD_ID, null));
        SetupMenus picked = selectInFirstMenu(runtime, setup, userId, day(2));

        SetupMenus nextPage = selectInFirstMenu(runtime, picked, userId, InteractionIds.NAV_FIRST_NEXT);

        // The first menu still announces the chosen first date, so the last one must stay usable.
        assertThat(nextPage.first().getPlaceholder().orElse("")).startsWith("First date: ");
        assertThat(nextPage.first().getOptions().getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        assertThat(nextPage.last().isDisabled()).isFalse();
        assertThat(nextPage.last().getOptions().getFirst().getValue()).isEqualTo(day(2));

        // ...and going back shows the chosen date as the selected entry again.
        SetupMenus back = selectInFirstMenu(runtime, nextPage, userId, InteractionIds.NAV_FIRST_PREV);
        assertThat(back.first().getOptions()).filteredOn(SelectMenu.Option::isDefault)
                .extracting(SelectMenu.Option::getValue).containsExactly(day(2));
        assertThat(back.last().isDisabled()).isFalse();
        runtime.close();
    }

    @Test
    @Disabled("Known issue: /poll list prints ids as \"#id\", but /poll repost only accepts the bare id")
    void pollRepost_acceptsTheIdExactlyAsPollListPrintsIt() throws Exception {
        FlowRuntime runtime = createRuntime();
        String creatorId = "98121";
        Poll poll = createPollThroughWhenFlow(runtime, creatorId, "98122", day(2), day(3), "98123");
        MessageChannel destination = postableChannel("98124", "98125");

        ChatInputInteractionEvent repostEvent = pollRepostEvent(client, "#" + poll.getId(), "98124", creatorId, "98122", destination);
        runtime.slashEvents().tryEmitNext(repostEvent);

        verify(repostEvent, timeout(1000)).editReply("Poll reposted.");
        runtime.close();
    }

    @Test
    void highLevelWhenFlow_whenFirstSelectionIsNoLongerOnOffer_isRejected() {
        FlowRuntime runtime = createRuntime();
        String userId = "98131";
        SetupMenus setup = startSetup(runtime, whenCommand(userId, FLOW_GUILD_ID, null));

        SelectMenuInteractionEvent stale = firstDateSelect(setup, userId, day(-1));
        runtime.selectEvents().tryEmitNext(stale);

        verify(stale.reply().withEphemeral(true), timeout(1000)).withContent("That date is no longer available. Run /when again.");
        verify(stale, never()).edit();
        runtime.close();
    }

    /** Regression: a setup message left open for days must not create a poll that starts in the past. */
    @Test
    void highLevelWhenFlow_whenLastDateMenuCarriesAFirstDateThatIsNoLongerOnOffer_createsNoPoll() {
        FlowRuntime runtime = createRuntime();
        String userId = "98141";
        SetupMenus setup = startSetup(runtime, whenCommand(userId, FLOW_GUILD_ID, null));
        SetupMenus yesterdaysSetup = new SetupMenus(setup.first(),
                SelectMenu.of(new WhenSetup(null, false, 0, dayDate(-1)).lastCustomId(), setup.last().getOptions()));

        SelectMenuInteractionEvent stale = lastDateSelect(yesterdaysSetup, userId, FLOW_GUILD_ID, day(2), postableChannel("98142", "98143"));
        runtime.selectEvents().tryEmitNext(stale);

        verify(stale.reply().withEphemeral(true), timeout(1000)).withContent("That date is no longer available. Run /when again.");
        verify(stale, never()).deferEdit();
        assertThat(pollStore.openPolls()).isEmpty();
        runtime.close();
    }

    private FlowRuntime createRuntime() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getDefaultListableBeanFactory().registerSingleton("clock", clock);
        context.getDefaultListableBeanFactory().registerSingleton("pollStore", pollStore);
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
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of(FLOW_GUILD_ID)));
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
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of(FLOW_GUILD_ID)));
        when(event.getClient()).thenReturn(client);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        DeferredReplies.stub(event);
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
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of(FLOW_GUILD_ID)));
        when(event.getClient()).thenReturn(client);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        DeferredReplies.stub(event);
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
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of(FLOW_GUILD_ID)));
        when(event.getClient()).thenReturn(client);
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(member.getBasePermissions()).thenReturn(Mono.just(PermissionSet.of(Permission.ADMINISTRATOR)));
        DeferredReplies.stub(event);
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

    private static ButtonInteractionEvent voteEvent(String pollId, LocalDate date, String userId) {
        return voteEvent(pollId, iso(date), userId);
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
        DeferredReplies.stub(event);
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

    /** An ISO date relative to today (UTC) on the bot's clock, so flows about "upcoming" or "past" dates stay that way. */
    private String day(int offsetFromToday) {
        return dayDate(offsetFromToday).toString();
    }

    /** The same day as {@link #day}, for what the domain works with rather than what Discord sends. */
    private LocalDate dayDate(int offsetFromToday) {
        return LocalDate.now(clock).plusDays(offsetFromToday);
    }

    private static List<String> isoDates(List<LocalDate> dates) {
        return dates.stream().map(LocalDate::toString).toList();
    }

    private static String iso(LocalDate date) {
        return date.toString();
    }

    /** A guild text channel the fake gateway resolves, with its guild and the members who can see it. */
    private GuildMessageChannel guildChannel(String channelId, String guildId, Member... members) {
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Guild guild = mock(Guild.class);
        when(guild.getId()).thenReturn(Snowflake.of(guildId));
        when(channel.getId()).thenReturn(Snowflake.of(channelId));
        when(channel.getGuildId()).thenReturn(Snowflake.of(guildId));
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(channel.getMembers()).thenReturn(Flux.just(members));
        when(channel.getMessageById(any(Snowflake.class))).thenReturn(Mono.empty());
        when(client.getChannelById(Snowflake.of(channelId))).thenReturn(Mono.<Channel>just(channel));
        return channel;
    }

    /** A channel offered as a repost destination, in which the requester holds {@code requesterPermissions}. */
    private static GuildMessageChannel repostDestination(String channelId, String guildId, String postedMessageId,
                                                         PermissionSet requesterPermissions) {
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono(postedMessageId);
        when(channel.getId()).thenReturn(Snowflake.of(channelId));
        when(channel.getGuildId()).thenReturn(Snowflake.of(guildId));
        when(channel.getEffectivePermissions(any(Snowflake.class))).thenReturn(Mono.just(requesterPermissions));
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);
        return channel;
    }

    private static Message deletableMessage(GuildMessageChannel channel, String messageId) {
        Message message = mock(Message.class);
        when(message.delete()).thenReturn(Mono.empty());
        when(channel.getMessageById(Snowflake.of(messageId))).thenReturn(Mono.just(message));
        return message;
    }

    /** A message in {@code channel} whose edits succeed; the returned mono records what was written. */
    private static MessageEditMono editableMessage(GuildMessageChannel channel, String messageId) {
        Message message = mock(Message.class);
        MessageEditMono editMono = mock(MessageEditMono.class);
        when(message.edit()).thenReturn(editMono);
        when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
        when(editMono.withComponents(anyList())).thenReturn(editMono);
        when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
        when(editMono.withFiles(any(MessageCreateFields.File[].class))).thenReturn(editMono);
        when(editMono.then()).thenReturn(Mono.empty());
        when(channel.getMessageById(Snowflake.of(messageId))).thenReturn(Mono.just(message));
        return editMono;
    }

    private static ChatInputInteractionEvent whenCommand(String userId, String guildId, String roleId) {
        return whenCommand(userId, guildId, roleId, null);
    }

    private static ChatInputInteractionEvent whenCommand(String userId, String guildId, String roleId, Boolean weekendsOnly) {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCommandName()).thenReturn("when");
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getGuildId()).thenReturn(Optional.ofNullable(guildId).map(Snowflake::of));
        when(event.getOptionAsSnowflake("role")).thenReturn(Optional.ofNullable(roleId).map(Snowflake::of));
        when(event.getOptionAsBoolean("weekends_only")).thenReturn(Optional.ofNullable(weekendsOnly));
        return event;
    }

    /** The two menus of a setup message, exactly as the bot rendered them. */
    private record SetupMenus(SelectMenu first, SelectMenu last) {
    }

    @SuppressWarnings("unchecked")
    private static SetupMenus menusIn(List<?> components) {
        List<ActionRow> rows = (List<ActionRow>) components;
        return new SetupMenus((SelectMenu) rows.get(0).getChildren().getFirst(), (SelectMenu) rows.get(1).getChildren().getFirst());
    }

    /** Sends {@code slashWhen} and returns the menus of the ephemeral setup message the bot replied with. */
    @SuppressWarnings("rawtypes")
    private static SetupMenus startSetup(FlowRuntime runtime, ChatInputInteractionEvent slashWhen) {
        runtime.slashEvents().tryEmitNext(slashWhen);
        ArgumentCaptor<List> components = ArgumentCaptor.forClass(List.class);
        verify(slashWhen.reply().withEphemeral(true).withContent("Select a date range"), timeout(1000)).withComponents(components.capture());
        return menusIn(components.getValue());
    }

    /** The menus the bot put on the setup message when it answered {@code select} by editing it. */
    @SuppressWarnings("rawtypes")
    private static SetupMenus editedMenus(SelectMenuInteractionEvent select) {
        ArgumentCaptor<List> components = ArgumentCaptor.forClass(List.class);
        verify(select.edit().withContent("Select a date range"), timeout(1000)).withComponents(components.capture());
        return menusIn(components.getValue());
    }

    /** A selection in the first-date menu, carrying the custom id the bot put on that menu. */
    private static SelectMenuInteractionEvent firstDateSelect(SetupMenus menus, String userId, String... values) {
        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(menus.first().getCustomId());
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getValues()).thenReturn(List.of(values));
        return event;
    }

    /** Selects in the first-date menu and returns the menus the bot re-rendered in answer. */
    private static SetupMenus selectInFirstMenu(FlowRuntime runtime, SetupMenus menus, String userId, String... values) {
        SelectMenuInteractionEvent select = firstDateSelect(menus, userId, values);
        runtime.selectEvents().tryEmitNext(select);
        return editedMenus(select);
    }

    /** A selection in the last-date menu, carrying the custom id the bot put on that menu. */
    @SuppressWarnings("unchecked")
    private static SelectMenuInteractionEvent lastDateSelect(SetupMenus menus, String userId, String guildId, String value, MessageChannel channel) {
        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        when(event.getCustomId()).thenReturn(menus.last().getCustomId());
        when(event.getInteraction().getUser().getId().asString()).thenReturn(userId);
        when(event.getInteraction().getGuildId()).thenReturn(Optional.ofNullable(guildId).map(Snowflake::of));
        when(event.getInteraction().getChannel()).thenReturn(Mono.just(channel));
        when(event.getValues()).thenReturn(List.of(value));
        when(event.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(event.deleteReply()).thenReturn(Mono.empty());
        return event;
    }

    /** A plain channel a poll can be posted into; the post comes back with {@code postedMessageId}. */
    private static MessageChannel postableChannel(String channelId, String postedMessageId) {
        MessageChannel channel = mock(MessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono(postedMessageId);
        when(channel.getId()).thenReturn(Snowflake.of(channelId));
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);
        return channel;
    }

    private interface FlowScenario {
        void run() throws Exception;
    }

    /** Runs {@code scenario} with vote refreshes applied at once instead of after the batching delay. */
    private static void withImmediatePollRefresh(FlowScenario scenario) throws Exception {
        String previousDelay = System.getProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
        System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", "0");
        try {
            scenario.run();
        } finally {
            if (previousDelay == null) {
                System.clearProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS");
            } else {
                System.setProperty("WHEN_POLL_UPDATE_BATCH_DELAY_MS", previousDelay);
            }
        }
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


