package dev.fotoply.discord.listeners;

import dev.fotoply.discord.GlobalCommandRegistrar;
import dev.fotoply.discord.listeners.slash.ConfigCommandHandler;
import dev.fotoply.discord.listeners.slash.PollCommandHandler;
import dev.fotoply.discord.listeners.slash.RemindCommandHandler;
import dev.fotoply.discord.listeners.slash.SlashCommandHandler;
import dev.fotoply.discord.listeners.slash.WhenCommandHandler;
import dev.fotoply.discord.service.ConfigService;
import dev.fotoply.discord.service.PermissionService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReadyNotificationService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.PollStore;
import dev.fotoply.discord.store.SessionStore;
import discord4j.core.GatewayDiscordClient;

import java.util.List;

import static org.mockito.Mockito.mock;

final class SlashCommandListenerTestFactory {

    private SlashCommandListenerTestFactory() {
    }

    static SlashCommandListener create(
            PollStore pollStore,
            SessionStore sessionStore,
            ReminderService reminderService,
            ReadyNotificationService readyNotificationService
    ) {
        ConfigService configService = new ConfigService(pollStore);
        PermissionService permissionService = new PermissionService();
        PollAttachmentService pollAttachmentService = new PollAttachmentService();
        PollService pollService = new PollService(pollStore, sessionStore, configService, readyNotificationService);

        PollButtonInteractionHandler pollButtonInteractionHandler = new PollButtonInteractionHandler(
                pollService,
                permissionService,
                pollAttachmentService
        );
        WhenSelectInteractionHandler whenSelectInteractionHandler = new WhenSelectInteractionHandler(pollService, pollAttachmentService);
        PollMessageContextHandler pollMessageContextHandler = new PollMessageContextHandler(pollService, permissionService, pollAttachmentService);
        PollReconciliationHandler pollReconciliationHandler = new PollReconciliationHandler(pollService);

        List<SlashCommandHandler> slashHandlers = List.of(
                new WhenCommandHandler(pollService),
                new PollCommandHandler(pollService, pollAttachmentService),
                new RemindCommandHandler(reminderService, permissionService),
                new ConfigCommandHandler(configService, permissionService, mock(GlobalCommandRegistrar.class))
        );

        return new SlashCommandListener(
                mock(GatewayDiscordClient.class),
                pollButtonInteractionHandler,
                whenSelectInteractionHandler,
                pollMessageContextHandler,
                pollReconciliationHandler,
                slashHandlers,
                false
        );
    }
}

