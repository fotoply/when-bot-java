package dev.fotoply.discord.listeners;

import dev.fotoply.discord.GlobalCommandRegistrar;
import dev.fotoply.discord.listeners.slash.ConfigCommandHandler;
import dev.fotoply.discord.listeners.slash.PollCommandHandler;
import dev.fotoply.discord.listeners.slash.RemindCommandHandler;
import dev.fotoply.discord.listeners.slash.SlashCommandHandler;
import dev.fotoply.discord.listeners.slash.WhenCommandHandler;
import dev.fotoply.discord.service.ConfigService;
import dev.fotoply.discord.service.PermissionService;
import dev.fotoply.discord.service.PollAttachmentService;
import dev.fotoply.discord.service.PollMessageService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.PollUpdateBatchService;
import dev.fotoply.discord.service.ReadyNotificationService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.PollStore;
import discord4j.core.GatewayDiscordClient;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class SlashCommandListenerTestFactory {

    private SlashCommandListenerTestFactory() {
    }

    static SlashCommandListener create(
            PollStore pollStore,
            ReminderService reminderService,
            ReadyNotificationService readyNotificationService
    ) {
        ConfigService configService = new ConfigService(pollStore);
        PermissionService permissionService = new PermissionService();
        PollMessageService pollMessageService = new PollMessageService(reminderService, new PollAttachmentService(), mock(GatewayDiscordClient.class));
        PollService pollService = new PollService(pollStore, configService, readyNotificationService, Clock.systemUTC());
        PollUpdateBatchService pollUpdateBatchService = mock(PollUpdateBatchService.class);
        when(pollUpdateBatchService.flushNow(org.mockito.ArgumentMatchers.anyString())).thenReturn(Mono.empty());

        PollInteractionHandler pollInteractionHandler = new PollInteractionHandler(
                pollService,
                permissionService,
                pollUpdateBatchService,
                reminderService
        );
        WhenSelectInteractionHandler whenSelectInteractionHandler = new WhenSelectInteractionHandler(pollService, pollMessageService);
        PollReconciliationHandler pollReconciliationHandler = new PollReconciliationHandler(pollService, reminderService);

        List<SlashCommandHandler> slashHandlers = List.of(
                new WhenCommandHandler(pollService),
                new PollCommandHandler(pollService, pollMessageService),
                new RemindCommandHandler(reminderService, permissionService),
                new ConfigCommandHandler(configService, permissionService, mock(GlobalCommandRegistrar.class))
        );

        return new SlashCommandListener(
                mock(GatewayDiscordClient.class),
                pollInteractionHandler,
                whenSelectInteractionHandler,
                pollReconciliationHandler,
                slashHandlers,
                false
        );
    }
}

