package dev.fotoply.discord.listeners;

import dev.fotoply.discord.DeferredReplies;
import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.ReadyNotificationService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import dev.fotoply.discord.store.SessionStore;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.event.domain.interaction.MessageInteractionEvent;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.command.ApplicationCommandInteractionOptionValue;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.InteractionApplicationCommandCallbackReplyMono;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.reactivestreams.Subscriber;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@Timeout(5)
class SlashCommandListenerTest {

    private PollStore pollStore;
    private SessionStore sessionStore;
    private ReminderService reminderService;
    private ReadyNotificationService readyNotificationService;
    private SlashCommandListener listener;

    @BeforeEach
    void setUp() {
        pollStore = mock(PollStore.class);
        sessionStore = new SessionStore();
        reminderService = mock(ReminderService.class);
        readyNotificationService = mock(ReadyNotificationService.class);
        listener = newListener(sessionStore);
    }

    @Test
    void dispatcher_slashCommandReceived_whenUnknown_safeNoOp() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class);
        when(event.getCommandName()).thenReturn("unexpected");

        listener.handleSlash(event).block();

        verifyNoInteractions(pollStore, reminderService, readyNotificationService);
    }

    @Test
    void dispatcher_selectCustomIdReceived_whenUnknown_safeNoOp() {
        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class);
        when(event.getCustomId()).thenReturn("unknown:select");

        listener.handleSelect(event).block();

        verifyNoInteractions(pollStore, reminderService, readyNotificationService);
    }

    @Test
    void dispatcher_buttonCustomIdReceived_whenUnknown_safeNoOp() {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class);
        when(event.getCustomId()).thenReturn("unknown:button");

        listener.handleButton(event).block();

        verifyNoInteractions(pollStore, reminderService, readyNotificationService);
    }

    @Test
    void dispatcher_messageContextCommandReceived_whenNonReopen_safeNoOp() {
        MessageInteractionEvent event = mock(MessageInteractionEvent.class);
        when(event.getCommandName()).thenReturn("Something else");

        listener.handleMessageContext(event).block();

        verifyNoInteractions(pollStore, reminderService, readyNotificationService);
    }

    @Test
    void pollSlash_subcommandLookup_whenMissing_repliesWithError() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of());

        listener.handleSlash(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Missing subcommand");
    }

    @Test
    void pollSlash_listRequested_whenNoOpenPolls_repliesExplicitly() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(sub.getName()).thenReturn("list");
        when(pollStore.openPolls()).thenReturn(List.of());

        listener.handleSlash(event).block();

        verify(event.reply().withEphemeral(true)).withContent("No open polls.");
    }

    @Test
    void pollSlash_listRequested_whenOpenPollsPresent_rendersExpectedPollLines() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        Poll newest = new Poll("poll-new", "channel-2", "creator", List.of("2026-04-20"), null, 2L);
        Poll older = new Poll("poll-old", "channel-1", "creator", List.of("2026-04-19"), null, 1L);

        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(sub.getName()).thenReturn("list");
        when(pollStore.openPolls()).thenReturn(List.of(newest, older));

        listener.handleSlash(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Open polls:\n- #poll-new in <#channel-2>\n- #poll-old in <#channel-1>\n");
    }

    @Test
    void pollSlash_listRequested_whenManyOpenPolls_staysWithinDiscordLimit() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        List<Poll> open = new ArrayList<>();
        for (int i = 1; i <= 80; i++) {
            open.add(new Poll("pollid%06d".formatted(i), "10000000000000%04d".formatted(i), "creator",
                    List.of("2026-04-19"), null, i));
        }

        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(sub.getName()).thenReturn("list");
        when(pollStore.openPolls()).thenReturn(open);

        listener.handleSlash(event).block();

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(event.reply().withEphemeral(true)).withContent(content.capture());
        String rendered = content.getValue();
        assertThat(rendered.length()).isLessThanOrEqualTo(2000);
        assertThat(rendered).startsWith("Open polls:\n");

        // The overflow notice has to account for every poll that was dropped, this one included.
        long listed = rendered.lines().filter(line -> line.startsWith("- #")).count();
        assertThat(listed).isBetween(1L, 79L);
        assertThat(rendered).endsWith("... and %d more\n".formatted(80 - listed));

        // ...and the list must run right up to the limit rather than bailing out early.
        int nextLineLength = "- #pollid%06d in <#10000000000000%04d>\n".formatted(listed + 1, listed + 1).length();
        assertThat(rendered.length() + nextLineLength).isGreaterThan(2000);
    }

    @Test
    void pollSlash_repostRequested_whenIdUnknown_repliesExplicitly() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption idOption = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue idValue = mock(ApplicationCommandInteractionOptionValue.class);

        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(sub.getName()).thenReturn("repost");
        when(sub.getOption("id")).thenReturn(Optional.of(idOption));
        when(idOption.getValue()).thenReturn(Optional.of(idValue));
        when(idValue.asString()).thenReturn("missing-id");
        when(pollStore.findById("missing-id")).thenReturn(Optional.empty());

        listener.handleSlash(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Unknown poll id");
    }

    @Test
    void pollSlash_repostRequested_whenRequesterNotCreator_rejected() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption idOption = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue idValue = mock(ApplicationCommandInteractionOptionValue.class);
        Poll poll = new Poll("poll-1", "channel-1", "creator-1", List.of("2026-04-19"), null, 0L);

        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(sub.getName()).thenReturn("repost");
        when(sub.getOption("id")).thenReturn(Optional.of(idOption));
        when(idOption.getValue()).thenReturn(Optional.of(idValue));
        when(idValue.asString()).thenReturn("poll-1");
        when(pollStore.findById("poll-1")).thenReturn(Optional.of(poll));
        when(event.getInteraction().getUser().getId().asString()).thenReturn("different-user");

        listener.handleSlash(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Only the poll creator can repost.");
    }

    @Test
    void pollSlash_repostRequested_whenProvidedDestinationNotTextSendable_repliesWithDestinationError() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption idOption = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption channelOption = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue idValue = mock(ApplicationCommandInteractionOptionValue.class);
        ApplicationCommandInteractionOptionValue channelValue = mock(ApplicationCommandInteractionOptionValue.class, RETURNS_DEEP_STUBS);
        Poll poll = new Poll("poll-2", "channel-1", "creator-1", List.of("2026-04-19"), null, 0L);

        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(sub.getName()).thenReturn("repost");
        when(sub.getOption("id")).thenReturn(Optional.of(idOption));
        when(idOption.getValue()).thenReturn(Optional.of(idValue));
        when(idValue.asString()).thenReturn("poll-2");
        when(sub.getOption("channel")).thenReturn(Optional.of(channelOption));
        when(channelOption.getValue()).thenReturn(Optional.of(channelValue));
        when(channelValue.asChannel().ofType(MessageChannel.class)).thenReturn(Mono.empty());
        when(pollStore.findById("poll-2")).thenReturn(Optional.of(poll));
        when(event.getInteraction().getUser().getId().asString()).thenReturn("creator-1");
        DeferredReplies.stub(event);

        listener.handleSlash(event).block();

        verify(event).editReply("Destination must be a text-sendable channel.");
    }

    @Test
    void pollSlash_subcommandLookup_whenUnknown_rejected() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);

        when(event.getCommandName()).thenReturn("poll");
        when(event.getOptions()).thenReturn(List.of(sub));
        when(sub.getName()).thenReturn("unknown-sub");

        listener.handleSlash(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Unknown poll subcommand");
    }

    @Test
    void whenSlash_initialInteraction_whenRoleProvided_storesRoleInSessionState() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCommandName()).thenReturn("when");
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u-when");
        when(event.getOptionAsSnowflake("role")).thenReturn(Optional.of(Snowflake.of("777")));

        listener.handleSlash(event).block();

        SessionStore.Session session = sessionStore.get("u-when", null);
        verify(event.reply()).withEphemeral(true);
        assertThat(session).isNotNull();
        assertThat(session.getRoleIds()).containsExactly("777");
        assertThat(session.getFirstDateStartIndex()).isZero();
    }

    @Test
    void whenSelect_firstDateSelection_whenValuesEmpty_repliesWithValidationError() {
        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(event.getValues()).thenReturn(List.of());
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u1");

        listener.handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("No selection received.");
    }

    @Test
    void whenSelect_firstDateSelection_whenNextNavigation_updatesSessionPageOffset() {
        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(event.getInteraction().getUser().getId().asString()).thenReturn("user-nav");
        when(event.getValues()).thenReturn(List.of(InteractionIds.NAV_FIRST_NEXT));

        listener.handleSelect(event).block();

        SessionStore.Session session = sessionStore.get("user-nav", null);
        assertThat(session).isNotNull();
        assertThat(session.getFirstDateStartIndex()).isEqualTo(23);
        verify(event.edit()).withContent("Select a date range");
    }

    @Test
    void whenSelect_firstDateSelection_whenDateInvalid_repliesWithValidationError() {
        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(event.getInteraction().getUser().getId().asString()).thenReturn("user-invalid");
        when(event.getValues()).thenReturn(List.of("not-a-date"));

        listener.handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Invalid first date.");
    }

    @Test
    void whenSelect_lastDateSelection_whenFirstDateMissing_repliesWithGuidance() {
        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u2");

        listener.handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Select first date before selecting last date.");
    }

    @Test
    void whenSelect_lastDateSelection_whenRangeReversed_repliesWithValidationError() {
        SessionStore reversedRangeSession = new SessionStore();
        reversedRangeSession.getOrCreate("u3", null).setFirstDate("2026-04-20");
        listener = newListener(reversedRangeSession);

        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u3");
        when(event.getValues()).thenReturn(List.of("2026-04-19"));

        listener.handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Last date must be on or after first date.");
    }

    @Test
    void whenSelect_lastDateSelection_whenRangeLargerThanTwentyDays_repliesWithValidationError() {
        SessionStore oversizedRangeSession = new SessionStore();
        oversizedRangeSession.getOrCreate("u-oversized", null).setFirstDate("2026-04-01");
        listener = newListener(oversizedRangeSession);

        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u-oversized");
        when(event.getValues()).thenReturn(List.of("2026-04-25"));

        listener.handleSelect(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Range must be 1-20 days inclusive.");
    }

    @Test
    void whenSelect_lastDateSelection_whenExactlyTwentyDaysAndNoTextChannel_defersWithoutCreatingPoll() {
        SessionStore exactTwentySession = new SessionStore();
        exactTwentySession.getOrCreate("u-exact", null).setFirstDate("2026-04-01");
        listener = newListener(exactTwentySession);

        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u-exact");
        when(event.getValues()).thenReturn(List.of("2026-04-20"));
        when(event.getInteraction().getChannel()).thenReturn(reactor.core.publisher.Mono.empty());

        listener.handleSelect(event).block();

        verify(event).deferEdit();
        verifyNoInteractions(pollStore);
    }

    @Test
    void buttonToggle_voteAction_whenPayloadInvalid_repliesWithError() {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.TOGGLE_PREFIX + "broken");

        listener.handleButton(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Invalid vote action.");
    }

    @Test
    void buttonViewToggle_toggleAction_whenPollMissing_repliesWithError() {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.VIEW_PREFIX + "missing");
        when(pollStore.findById("missing")).thenReturn(Optional.empty());

        listener.handleButton(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Cannot toggle view for this poll.");
    }

    @Test
    void buttonToggle_voteAction_whenStoreRejectsVote_repliesWithError() throws Exception {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.TOGGLE_PREFIX + "poll-1:2026-04-19");
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u-voter");
        when(pollStore.toggleVote("poll-1", "2026-04-19", "u-voter")).thenReturn(false);

        listener.handleButton(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Vote rejected. Poll may be closed or date invalid.");
    }

    @Test
    void buttonClose_closeAction_whenPollMissing_repliesWithNotFound() {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.CLOSE_PREFIX + "missing");
        when(pollStore.findById("missing")).thenReturn(Optional.empty());
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of("123"));

        listener.handleButton(event).block();

        verify(event.reply().withEphemeral(true)).withContent("Poll not found.");
    }

    /**
     * Every gateway subscription funnels its failures here. Swallowing rather than propagating is what
     * keeps one bad interaction from tearing down the whole event stream for the rest of the process.
     */
    @Test
    void logAndSwallow_whenAHandlerFails_completesEmptyInsteadOfPropagating() {
        assertThat(listener.logAndSwallow(new RuntimeException("handler blew up")).block()).isNull();
    }

    private SlashCommandListener newListener(SessionStore store) {
        return SlashCommandListenerTestFactory.create(
                pollStore,
                store,
                reminderService,
                readyNotificationService
        );
    }

    /**
     * A deep-stubbed reply mono never signals, so any production path that <em>composes</em> it
     * (rather than returning it directly) hangs on {@code block()}. Make the reply behave like a
     * real empty {@code Mono<Void>} so subscribing actually terminates and the assertions below
     * mean "the reply was sent", not merely "the reply was built".
     */
    private static void completeRepliesOf(ChatInputInteractionEvent event) {
        InteractionApplicationCommandCallbackReplyMono reply = event.reply().withEphemeral(true);
        when(reply.withContent(anyString())).thenReturn(reply);
        completeEmpty(reply);
    }

    @SuppressWarnings("unchecked")
    private static void completeEmpty(Mono<Void> mono) {
        doAnswer(invocation -> {
            Subscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(mono).subscribe(any(CoreSubscriber.class));
        doAnswer(invocation -> {
            Subscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(mono).subscribe(any(Subscriber.class));
    }
}



