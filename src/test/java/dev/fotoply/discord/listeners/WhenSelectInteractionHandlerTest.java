package dev.fotoply.discord.listeners;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.SessionStore;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.InteractionCallbackSpecDeferEditMono;
import discord4j.core.spec.MessageCreateFields;
import discord4j.core.spec.MessageCreateMono;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WhenSelectInteractionHandlerTest {

    @Test
    void firstSelect_whenNavigationSelected_editsPagedMenus() {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        ReminderService reminderService = mock(ReminderService.class);
        when(reminderService.nonRespondersForPoll(any())).thenReturn(Mono.just(Set.of()));
        SessionStore.Session session = new SessionStore.Session();
        session.setFirstDateStartIndex(0);
        session.setFirstDate("2026-04-20");
        when(pollService.getOrCreateWhenSession("u1")).thenReturn(session);
        when(pollService.listUpcomingUtcDates(90)).thenReturn(List.of("2026-04-20", "2026-04-21", "2026-04-22"));
        when(pollService.formatDateLabel("2026-04-20")).thenReturn("Sun 20/04");
        when(pollService.buildFirstDateOptionsPage(anyList(), any(Integer.class), any())).thenReturn(
                List.of(SelectMenu.Option.of("next", InteractionIds.NAV_FIRST_NEXT))
        );

        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_FIRST);
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u1");
        when(event.getValues()).thenReturn(List.of(InteractionIds.NAV_FIRST_NEXT));

        new WhenSelectInteractionHandler(pollService, attachmentService, reminderService).handleSelect(event).block();

        verify(event.edit().withContent("Select a date range")).withComponents(anyList());
        assertThat(session.getFirstDateStartIndex()).isEqualTo(23);
    }

    @Test
    void lastSelect_whenCreatePollThrows_isSwallowed() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        ReminderService reminderService = mock(ReminderService.class);
        when(reminderService.nonRespondersForPoll(any())).thenReturn(Mono.just(Set.of()));

        SessionStore.Session session = new SessionStore.Session();
        session.setFirstDate("2026-05-01");
        when(pollService.findWhenSession("u2")).thenReturn(session);
        when(pollService.isIsoDate("2026-05-01")).thenReturn(true);
        when(pollService.buildDateRangeInclusive("2026-05-01", "2026-05-01")).thenReturn(List.of("2026-05-01"));
        when(pollService.createPollForDateRange(anyString(), anyString(), anyList(), any())).thenThrow(new RuntimeException("create failed"));

        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u2");
        when(event.getValues()).thenReturn(List.of("2026-05-01"));
        when(event.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(event.getInteraction().getChannel()).thenReturn(Mono.just(channel));
        when(channel.getId()).thenReturn(Snowflake.of("2002"));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.empty());

        new WhenSelectInteractionHandler(pollService, attachmentService, reminderService).handleSelect(event).block();

        verify(channel, never()).createMessage(anyString());
    }

    @Test
    void lastSelect_whenPostingFailsAndCleanupThrows_isSwallowed() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        ReminderService reminderService = mock(ReminderService.class);
        when(reminderService.nonRespondersForPoll(any())).thenReturn(Mono.just(Set.of()));

        SessionStore.Session session = new SessionStore.Session();
        session.setFirstDate("2026-05-02");
        Poll poll = new Poll("poll-1", "2102", "u3", List.of("2026-05-02"), null, 0L);
        when(pollService.findWhenSession("u3")).thenReturn(session);
        when(pollService.isIsoDate("2026-05-02")).thenReturn(true);
        when(pollService.buildDateRangeInclusive("2026-05-02", "2026-05-02")).thenReturn(List.of("2026-05-02"));
        when(pollService.createPollForDateRange(anyString(), anyString(), anyList(), any())).thenReturn(poll);
        when(attachmentService.buildGridImageFile(any(), any(), any())).thenReturn(Mono.just(Optional.empty()));
        org.mockito.Mockito.doThrow(new RuntimeException("cleanup failed")).when(pollService).removePoll("poll-1");

        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono failedCreateMono = failedMessageCreateMono(new RuntimeException("post failed"));

        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u3");
        when(event.getValues()).thenReturn(List.of("2026-05-02"));
        when(event.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(event.getInteraction().getChannel()).thenReturn(Mono.just(channel));
        when(channel.getId()).thenReturn(Snowflake.of("2102"));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.empty());
        when(channel.createMessage(anyString())).thenReturn(failedCreateMono);
        when(failedCreateMono.withComponents(anyList())).thenReturn(failedCreateMono);

        new WhenSelectInteractionHandler(pollService, attachmentService, reminderService).handleSelect(event).block();

        verify(pollService).removePoll("poll-1");
    }

    @Test
    void lastSelect_whenGridAttachmentPresent_addsFileAndHandlesPersistFailure() throws Exception {
        PollService pollService = mock(PollService.class);
        PollAttachmentService attachmentService = mock(PollAttachmentService.class);
        ReminderService reminderService = mock(ReminderService.class);
        when(reminderService.nonRespondersForPoll(any())).thenReturn(Mono.just(Set.of()));
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        SessionStore.Session session = new SessionStore.Session();
        session.setFirstDate("2026-05-03");
        Poll poll = new Poll("poll-2", "2202", "u4", List.of("2026-05-03"), null, 0L);
        when(pollService.findWhenSession("u4")).thenReturn(session);
        when(pollService.isIsoDate("2026-05-03")).thenReturn(true);
        when(pollService.buildDateRangeInclusive("2026-05-03", "2026-05-03")).thenReturn(List.of("2026-05-03"));
        when(pollService.createPollForDateRange(anyString(), anyString(), anyList(), any())).thenReturn(poll);
        MessageCreateFields.File gridFile = mock(MessageCreateFields.File.class);
        when(attachmentService.buildGridImageFile(any(), any(), any())).thenReturn(Mono.just(Optional.of(gridFile)));
        org.mockito.Mockito.doThrow(new RuntimeException("persist failed"))
                .when(pollService)
                .linkPollMessage("poll-2", "2202", "2203");

        SelectMenuInteractionEvent event = mock(SelectMenuInteractionEvent.class, RETURNS_DEEP_STUBS);
        MessageChannel channel = mock(MessageChannel.class);
        InteractionCallbackSpecDeferEditMono deferEditMono = mock(InteractionCallbackSpecDeferEditMono.class);
        MessageCreateMono createMono = completedMessageCreateMono("2203");

        when(event.getCustomId()).thenReturn(InteractionIds.WHEN_LAST);
        when(event.getInteraction().getUser().getId().asString()).thenReturn("u4");
        when(event.getValues()).thenReturn(List.of("2026-05-03"));
        when(event.deferEdit()).thenReturn(deferEditMono);
        when(deferEditMono.then(any(Mono.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(event.getInteraction().getChannel()).thenReturn(Mono.just(channel));
        when(channel.getId()).thenReturn(Snowflake.of("2202"));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("9001")));
        when(event.getClient()).thenReturn(client);
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);
        when(createMono.withFiles(any(MessageCreateFields.File.class))).thenReturn(createMono);

        new WhenSelectInteractionHandler(pollService, attachmentService, reminderService).handleSelect(event).block();

        verify(createMono).withFiles(any(MessageCreateFields.File.class));
        verify(pollService).linkPollMessage("poll-2", "2202", "2203");
    }

    @SuppressWarnings("unchecked")
    private static MessageCreateMono completedMessageCreateMono(String messageId) {
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        Message sent = mock(Message.class, RETURNS_DEEP_STUBS);
        when(sent.getId()).thenReturn(Snowflake.of(messageId));
        org.mockito.Mockito.doAnswer(invocation -> {
            CoreSubscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onNext(sent);
            subscriber.onComplete();
            return null;
        }).when(createMono).subscribe((CoreSubscriber<? super Message>) any());
        org.mockito.Mockito.doAnswer(invocation -> {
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
        org.mockito.Mockito.doAnswer(invocation -> {
            CoreSubscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onError(error);
            return null;
        }).when(createMono).subscribe((CoreSubscriber<? super Message>) any());
        org.mockito.Mockito.doAnswer(invocation -> {
            Subscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onError(error);
            return null;
        }).when(createMono).subscribe((Subscriber<? super Message>) any());
        when(createMono.flatMap(any(Function.class))).thenReturn(Mono.error(error));
        return createMono;
    }
}


