package dev.fotoply.discord.listeners;

import dev.fotoply.discord.service.ReadyNotificationService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(5)
class SlashCommandListenerInteractionFlowTest {

    private PollStore pollStore;
    private ReminderService reminderService;
    private ReadyNotificationService readyNotificationService;
    private SlashCommandListener listener;

    @BeforeEach
    void setUp() {
        pollStore = mock(PollStore.class);
        reminderService = mock(ReminderService.class);
        readyNotificationService = mock(ReadyNotificationService.class);
        listener = new SlashCommandListener(
                mock(GatewayDiscordClient.class),
                pollStore,
                new dev.fotoply.discord.store.SessionStore(),
                reminderService,
                readyNotificationService,
                false
        );
    }

    @Test
    void buttonClose_closeAction_whenRequesterIsNotCreatorAndNotAdmin_repliesWithAuthorizationError() {
        ButtonInteractionEvent event = SlashCommandListenerFixtures.closeButtonEvent("poll-1", "user-x", PermissionSet.none());
        Poll poll = new Poll("poll-1", "channel-1", "creator-1", List.of("2026-04-19"), null, 0L);
        when(pollStore.findById("poll-1")).thenReturn(Optional.of(poll));

        listener.handleButton(event).subscribe();

        verify(event.reply().withEphemeral(true)).withContent("Only poll creator or admin can close this poll.");
    }

    @Test
    void buttonClose_closeAction_whenAdminClosesPoll_cancelsPendingReadyAndAttemptsRefresh() throws Exception {
        PermissionSet admin = PermissionSet.of(Permission.ADMINISTRATOR);
        ButtonInteractionEvent event = SlashCommandListenerFixtures.closeButtonEvent("poll-2", "admin-user", admin);
        Poll poll = new Poll("poll-2", "channel-1", "creator-1", List.of("2026-04-19"), null, 0L);

        when(event.getInteraction().getMessage()).thenReturn(Optional.empty());
        when(pollStore.findById("poll-2")).thenReturn(Optional.of(poll));
        when(pollStore.closePoll("poll-2")).thenReturn(true);

        listener.handleButton(event).subscribe();

        verify(pollStore).closePoll("poll-2");
        verify(readyNotificationService).cancelPending("poll-2");
        verify(event.reply().withEphemeral(true)).withContent("Could not resolve poll message.");
    }
}






