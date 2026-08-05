package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.service.PermissionService;
import dev.fotoply.discord.service.ReminderService;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.entity.Member;
import discord4j.rest.util.PermissionSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RemindCommandHandlerTest {

    private ReminderService reminderService;
    private PermissionService permissionService;
    private RemindCommandHandler handler;

    @BeforeEach
    void setUp() {
        reminderService = mock(ReminderService.class);
        permissionService = mock(PermissionService.class);
        handler = new RemindCommandHandler(reminderService, permissionService);
    }

    /** A failed permission lookup must not abort the command; it degrades to "no permissions". */
    @Test
    void handle_whenPermissionLookupFails_fallsBackToNoPermissionsAndRepliesWithAdminOnlyError() {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);
        when(member.getBasePermissions()).thenReturn(Mono.error(new RuntimeException("gateway down")));
        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("1")));
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of("2"));
        when(event.getInteraction().getUser().getId()).thenReturn(Snowflake.of("3"));
        when(event.getOptions()).thenReturn(List.of());
        when(permissionService.isAdmin(PermissionSet.none())).thenReturn(false);

        subscribeExpectingNoError(handler.handle(event));

        verify(event.reply().withEphemeral(true)).withContent("Admin only command.");
    }

    @Test
    void handle_whenNonAdmin_repliesWithAdminOnlyError() {
        PermissionSet perms = PermissionSet.none();
        ChatInputInteractionEvent event = baseEvent(perms, List.of());
        when(permissionService.isAdmin(perms)).thenReturn(false);

        subscribeExpectingNoError(handler.handle(event));

        verify(event.reply().withEphemeral(true)).withContent("Admin only command.");
    }

    @Test
    void handle_whenUnknownSubcommand_repliesWithUnknownSubcommandError() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption subcommand = mock(ApplicationCommandInteractionOption.class);
        when(subcommand.getName()).thenReturn("later");

        ChatInputInteractionEvent event = baseEvent(perms, List.of(subcommand));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        subscribeExpectingNoError(handler.handle(event));

        verify(event.reply().withEphemeral(true)).withContent("Unknown remind subcommand");
    }

    @Test
    void handle_whenNowSubcommand_sendsCurrentChannelReminderSweep() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption subcommand = mock(ApplicationCommandInteractionOption.class);
        when(subcommand.getName()).thenReturn("now");

        ChatInputInteractionEvent event = baseEvent(perms, List.of(subcommand));
        when(permissionService.isAdmin(perms)).thenReturn(true);
        when(reminderService.sendReminders(true, "2")).thenReturn(Mono.just(3));

        subscribeExpectingNoError(handler.handle(event));

        verify(reminderService).sendReminders(true, "2");
        verify(event).editReply("Reminder sweep completed. Poll batches reminded: 3");
    }

    private static void subscribeExpectingNoError(Mono<Void> result) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        result.subscribe(ignored -> {
        }, error::set);
        assertThat(error.get()).isNull();
    }

    private ChatInputInteractionEvent baseEvent(PermissionSet perms,
                                                List<ApplicationCommandInteractionOption> options) {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);
        when(member.getBasePermissions()).thenReturn(Mono.just(perms));

        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of("2"));
        when(event.getInteraction().getUser().getId().asString()).thenReturn("123");
        when(event.getInteraction().getGuildId()).thenReturn(Optional.of(Snowflake.of("456")));
        when(event.getOptions()).thenReturn(options);
        when(event.deferReply().withEphemeral(true).then(ArgumentMatchers.<Mono<Integer>>any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        return event;
    }
}




