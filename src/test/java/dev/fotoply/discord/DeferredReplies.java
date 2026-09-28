package dev.fotoply.discord;

import discord4j.core.event.domain.interaction.DeferrableInteractionEvent;
import discord4j.core.object.entity.Message;
import discord4j.core.spec.InteractionCallbackSpecDeferReplyMono;
import discord4j.core.spec.InteractionReplyEditMono;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Handlers that acknowledge first and answer later compose {@code deferReply()} with further work,
 * so a deep-stubbed defer mono (which never signals) would hang them. This makes the defer a real
 * completing {@code Mono<Void>} and lets {@code editReply} succeed, so tests can verify the answer
 * with {@code verify(event).editReply("...")}.
 */
public final class DeferredReplies {

    private DeferredReplies() {
    }

    @SuppressWarnings("unchecked")
    public static InteractionCallbackSpecDeferReplyMono stub(DeferrableInteractionEvent event) {
        InteractionCallbackSpecDeferReplyMono defer = mock(InteractionCallbackSpecDeferReplyMono.class);
        doAnswer(invocation -> {
            CoreSubscriber<? super Void> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(defer).subscribe((CoreSubscriber<? super Void>) any());
        when(defer.withEphemeral(anyBoolean())).thenReturn(defer);
        // Operators on a plain mock return null, so chaining after the defer behaves as after an
        // acknowledgement that has already gone through.
        when(defer.then(any(Mono.class))).thenAnswer(invocation -> Mono.<Void>empty().then((Mono<?>) invocation.getArgument(0)));
        when(event.deferReply()).thenReturn(defer);
        InteractionReplyEditMono edit = mock(InteractionReplyEditMono.class);
        doAnswer(invocation -> {
            CoreSubscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onComplete();
            return null;
        }).when(edit).subscribe((CoreSubscriber<? super Message>) any());
        when(event.editReply(anyString())).thenReturn(edit);
        return defer;
    }
}
