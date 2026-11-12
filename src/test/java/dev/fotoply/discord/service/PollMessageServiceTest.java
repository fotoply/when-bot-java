package dev.fotoply.discord.service;

import dev.fotoply.discord.service.PollMessageService.PollMessage;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.PollRender;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.MessageCreateFields;
import discord4j.core.spec.MessageCreateMono;
import discord4j.core.spec.MessageEditMono;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static dev.fotoply.discord.TestDates.dates;

class PollMessageServiceTest {

    private final ReminderService reminderService = mock(ReminderService.class);
    private final PollAttachmentService attachmentService = mock(PollAttachmentService.class);
    private final GatewayDiscordClient client = mock(GatewayDiscordClient.class);
    private final PollMessageService service = new PollMessageService(reminderService, attachmentService, client);

    private Poll poll() {
        return new Poll("poll-1", "1001", "creator-1", dates("2026-04-19", "2026-04-20"), null, 0L);
    }

    private void nobodyPending() {
        when(reminderService.nonRespondersForDisplay(any())).thenReturn(Mono.just(Set.of()));
    }

    private void noGridImage() {
        when(attachmentService.buildGridImageFile(any(), any(), any())).thenReturn(Mono.just(Optional.empty()));
    }

    @Test
    void render_buildsContentAndComponentsFromThePollAndTheDisplayedNonResponders() {
        Poll poll = poll();
        when(reminderService.nonRespondersForDisplay(poll)).thenReturn(Mono.just(Set.of("u1")));
        noGridImage();

        PollMessage message = service.render(poll, Optional.empty()).block();

        assertThat(message.content()).isEqualTo(PollRender.buildContent(poll, Set.of("u1")));
        assertThat(message.components()).hasSameSizeAs(PollRender.buildComponents(poll));
        assertThat(message.gridImage()).isEmpty();
    }

    @Test
    void render_passesTheGuildAndTheClientOnToTheGridImageLookup() {
        Poll poll = poll();
        nobodyPending();
        MessageCreateFields.File gridFile = mock(MessageCreateFields.File.class);
        Optional<Snowflake> guildId = Optional.of(Snowflake.of("3003"));
        when(attachmentService.buildGridImageFile(poll, guildId, client)).thenReturn(Mono.just(Optional.of(gridFile)));

        PollMessage message = service.render(poll, guildId).block();

        assertThat(message.gridImage()).containsSame(gridFile);
    }

    @Test
    void post_withoutGridImage_createsTheMessageWithContentAndComponentsOnly() {
        Poll poll = poll();
        nobodyPending();
        noGridImage();
        MessageChannel channel = mock(MessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono("2002");
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);

        Message posted = service.post(channel, poll, Optional.empty()).block();

        assertThat(posted.getId()).isEqualTo(Snowflake.of("2002"));
        verify(channel).createMessage(PollRender.buildContent(poll, Set.of()));
        verify(createMono).withComponents(anyList());
        verify(createMono, never()).withFiles(any(MessageCreateFields.File.class));
    }

    @Test
    void post_withGridImage_attachesTheFile() {
        Poll poll = poll();
        nobodyPending();
        MessageCreateFields.File gridFile = mock(MessageCreateFields.File.class);
        when(attachmentService.buildGridImageFile(any(), any(), any())).thenReturn(Mono.just(Optional.of(gridFile)));
        MessageChannel channel = mock(MessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono("2003");
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.withComponents(anyList())).thenReturn(createMono);
        when(createMono.withFiles(any(MessageCreateFields.File.class))).thenReturn(createMono);

        Message posted = service.post(channel, poll, Optional.empty()).block();

        assertThat(posted.getId()).isEqualTo(Snowflake.of("2003"));
        verify(createMono).withFiles(gridFile);
    }

    @Test
    void edit_withoutGridImage_replacesContentAndComponentsAndDropsOldAttachments() {
        Poll poll = poll();
        nobodyPending();
        noGridImage();
        Message target = mock(Message.class);
        MessageEditMono editMono = editMono(target);

        service.edit(target, poll, Optional.empty()).block();

        verify(editMono).withContentOrNull(PollRender.buildContent(poll, Set.of()));
        verify(editMono).withComponents(anyList());
        verify(editMono).withAttachmentsOrNull(List.of());
        verify(editMono, never()).withFiles(any(MessageCreateFields.File.class));
    }

    @Test
    void edit_withGridImage_attachesTheNewFile() {
        Poll poll = poll();
        nobodyPending();
        MessageCreateFields.File gridFile = mock(MessageCreateFields.File.class);
        when(attachmentService.buildGridImageFile(any(), any(), any())).thenReturn(Mono.just(Optional.of(gridFile)));
        Message target = mock(Message.class);
        MessageEditMono editMono = editMono(target);
        when(editMono.withFiles(any(MessageCreateFields.File.class))).thenReturn(editMono);

        service.edit(target, poll, Optional.empty()).block();

        verify(editMono).withAttachmentsOrNull(List.of());
        verify(editMono).withFiles(eq(gridFile));
    }

    private static MessageEditMono editMono(Message target) {
        MessageEditMono editMono = mock(MessageEditMono.class);
        when(target.edit()).thenReturn(editMono);
        when(editMono.withContentOrNull(anyString())).thenReturn(editMono);
        when(editMono.withComponents(anyList())).thenReturn(editMono);
        when(editMono.withAttachmentsOrNull(anyList())).thenReturn(editMono);
        when(editMono.then()).thenReturn(Mono.empty());
        return editMono;
    }

    @SuppressWarnings("unchecked")
    private static MessageCreateMono completedMessageCreateMono(String messageId) {
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        Message sent = mock(Message.class);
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
}
