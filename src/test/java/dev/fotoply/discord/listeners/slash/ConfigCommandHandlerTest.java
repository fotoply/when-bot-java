package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.DeferredReplies;
import dev.fotoply.discord.GlobalCommandRegistrar;
import dev.fotoply.discord.service.ConfigService;
import dev.fotoply.discord.service.PermissionService;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.command.ApplicationCommandInteractionOptionValue;
import discord4j.core.object.entity.Member;
import discord4j.rest.util.PermissionSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfigCommandHandlerTest {

    private ConfigService configService;
    private PermissionService permissionService;
    private GlobalCommandRegistrar globalCommandRegistrar;
    private ConfigCommandHandler handler;

    @BeforeEach
    void setUp() {
        configService = mock(ConfigService.class);
        permissionService = mock(PermissionService.class);
        globalCommandRegistrar = mock(GlobalCommandRegistrar.class);
        handler = new ConfigCommandHandler(configService, permissionService, globalCommandRegistrar);
    }

    @Test
    void handle_whenNonAdmin_repliesWithAdminOnlyError() {
        ChatInputInteractionEvent event = baseEvent(PermissionSet.none(), Optional.of(Snowflake.of("1")), List.of());
        when(permissionService.isAdmin(PermissionSet.none())).thenReturn(false);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Admin only command.");
    }

    @Test
    void handle_whenGuildMissing_repliesWithGuildOnlyError() {
        PermissionSet perms = PermissionSet.none();
        ChatInputInteractionEvent event = baseEvent(perms, Optional.empty(), List.of());
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("This command can only run in a guild channel.");
    }

    @Test
    void handle_whenSubcommandMissing_repliesWithMissingSubcommand() {
        PermissionSet perms = PermissionSet.none();
        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of());
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Missing subcommand");
    }

    @Test
    void handle_whenUnknownSubcommand_repliesWithUnknownSubcommandError() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption unknown = mock(ApplicationCommandInteractionOption.class);
        when(unknown.getName()).thenReturn("unexpected");

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(unknown));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Unknown config subcommand");
    }

    @Test
    void remindersSubcommand_whenActionShow_repliesWithSummary() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption reminders = mock(ApplicationCommandInteractionOption.class);
        when(reminders.getName()).thenReturn("reminders");
        when(reminders.getOption("action")).thenReturn(Optional.empty());
        when(configService.remindersSummary("2")).thenReturn("summary-value");

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(reminders));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("summary-value");
    }

    @Test
    void remindersSubcommand_whenSetValidationFails_repliesWithValidationError() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption reminders = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption actionOption = stringOption("set");
        ApplicationCommandInteractionOption enabledOption = booleanOption(true);
        ApplicationCommandInteractionOption intervalOption = longOption(12L);
        ApplicationCommandInteractionOption startTimeOption = stringOption("08:30");
        when(reminders.getName()).thenReturn("reminders");
        when(reminders.getOption("action")).thenReturn(Optional.of(actionOption));
        when(reminders.getOption("enabled")).thenReturn(Optional.of(enabledOption));
        when(reminders.getOption("interval_hours")).thenReturn(Optional.of(intervalOption));
        when(reminders.getOption("start_time")).thenReturn(Optional.of(startTimeOption));

        when(configService.setReminders("2", true, 12L, "08:30", true))
                .thenReturn("Invalid start_time. Use HH:mm with minutes at 00, or clear.");

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(reminders));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Invalid start_time. Use HH:mm with minutes at 00, or clear.");
    }

    @Test
    void remindersSubcommand_whenActionUnknown_repliesWithUnknownAction() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption reminders = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption actionOption = stringOption("unexpected");
        when(reminders.getName()).thenReturn("reminders");
        when(reminders.getOption("action")).thenReturn(Optional.of(actionOption));

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(reminders));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Unknown action");
    }

    @Test
    void readySubcommand_whenActionShow_repliesWithSummary() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption ready = mock(ApplicationCommandInteractionOption.class);
        when(ready.getName()).thenReturn("ready");
        when(ready.getOption("action")).thenReturn(Optional.empty());
        when(configService.readySummary("2")).thenReturn("ready-summary-value");

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(ready));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("ready-summary-value");
    }

    @Test
    void readySubcommand_whenSetSucceeds_repliesWithUpdatedMessage() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption ready = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption actionOption = stringOption("set");
        ApplicationCommandInteractionOption enabledOption = booleanOption(false);
        ApplicationCommandInteractionOption delayOption = stringOption("5m");
        when(ready.getName()).thenReturn("ready");
        when(ready.getOption("action")).thenReturn(Optional.of(actionOption));
        when(ready.getOption("enabled")).thenReturn(Optional.of(enabledOption));
        when(ready.getOption("delay")).thenReturn(Optional.of(delayOption));
        when(configService.setReady("2", false, "5m", true)).thenReturn(null);

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(ready));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Ready config updated.");
    }

    @Test
    void readySubcommand_whenActionUnknown_repliesWithUnknownAction() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption ready = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption actionOption = stringOption("wat");
        when(ready.getName()).thenReturn("ready");
        when(ready.getOption("action")).thenReturn(Optional.of(actionOption));

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(ready));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Unknown action");
    }

    @Test
    void readySubcommand_whenSetValidationFails_repliesWithValidationError() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption ready = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption actionOption = stringOption("set");
        ApplicationCommandInteractionOption enabledOption = booleanOption(true);
        ApplicationCommandInteractionOption delayOption = stringOption("later");
        when(ready.getName()).thenReturn("ready");
        when(ready.getOption("action")).thenReturn(Optional.of(actionOption));
        when(ready.getOption("enabled")).thenReturn(Optional.of(enabledOption));
        when(ready.getOption("delay")).thenReturn(Optional.of(delayOption));
        when(configService.setReady("2", true, "later", true)).thenReturn("Invalid ready delay");

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(ready));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Invalid ready delay");
    }

    @Test
    void defaultRoleSubcommand_whenSetMissingRole_repliesWithMissingRoleOption() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption defaultRole = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption actionOption = stringOption("set");
        when(defaultRole.getName()).thenReturn("default-role");
        when(defaultRole.getOption("action")).thenReturn(Optional.of(actionOption));
        when(defaultRole.getOption("role")).thenReturn(Optional.empty());

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(defaultRole));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Missing role option.");
    }

    @Test
    void defaultRoleSubcommand_whenSetToTheEveryoneRole_refusesAndStoresNothing() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption defaultRole = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue roleValue = mock(ApplicationCommandInteractionOptionValue.class);
        ApplicationCommandInteractionOption roleOption = mock(ApplicationCommandInteractionOption.class);
        when(roleValue.asSnowflake()).thenReturn(Snowflake.of("1"));
        when(roleOption.getValue()).thenReturn(Optional.of(roleValue));
        when(defaultRole.getName()).thenReturn("default-role");
        ApplicationCommandInteractionOption actionOption = stringOption("set");
        when(defaultRole.getOption("action")).thenReturn(Optional.of(actionOption));
        when(defaultRole.getOption("role")).thenReturn(Optional.of(roleOption));

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(defaultRole));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent(
                "@everyone cannot be the default role. Clear the default role to ask everyone who can see the channel.");
        verify(configService, never()).setDefaultRole(anyString(), anyString());
    }

    @Test
    void defaultRoleSubcommand_whenActionUnknown_repliesWithUnknownAction() {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption defaultRole = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOption actionOption = stringOption("nope");
        when(defaultRole.getName()).thenReturn("default-role");
        when(defaultRole.getOption("action")).thenReturn(Optional.of(actionOption));

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(defaultRole));
        when(permissionService.isAdmin(perms)).thenReturn(true);

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Unknown action");
    }

    @Test
    void refreshCommandsSubcommand_whenRegistrarSucceeds_repliesWithSuccessMessage() throws Exception {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption refresh = mock(ApplicationCommandInteractionOption.class);
        when(refresh.getName()).thenReturn("refresh-commands");
        AtomicReference<String> refreshThread = new AtomicReference<>();
        when(globalCommandRegistrar.refreshCommands()).thenAnswer(invocation -> {
            refreshThread.set(Thread.currentThread().getName());
            return new GlobalCommandRegistrar.RefreshCommandsResult("global", 4);
        });

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(refresh));
        when(permissionService.isAdmin(perms)).thenReturn(true);
        DeferredReplies.stub(event);

        handler.handle(event).block(Duration.ofSeconds(5));

        verify(event.deferReply()).withEphemeral(true);
        verify(event).editReply("Commands refreshed (global). Synced: 4.");
        // The refresh is a chain of blocking REST calls; it must not run on the event thread.
        assertThat(refreshThread.get()).startsWith("boundedElastic");
    }

    @Test
    void refreshCommandsSubcommand_whenRegistrarFails_repliesWithErrorMessage() throws Exception {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption refresh = mock(ApplicationCommandInteractionOption.class);
        when(refresh.getName()).thenReturn("refresh-commands");
        org.mockito.Mockito.doThrow(new RuntimeException("boom")).when(globalCommandRegistrar).refreshCommands();

        ChatInputInteractionEvent event = baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(refresh));
        when(permissionService.isAdmin(perms)).thenReturn(true);
        DeferredReplies.stub(event);

        handler.handle(event).block(Duration.ofSeconds(5));

        verify(event).editReply("Failed to refresh commands. Check logs for details.");
    }

    /**
     * Subscribes and surfaces anything the chain reports. Assembling the reply is not the same as
     * returning it: the mocked reply records {@code withContent} either way, so a handler branch that
     * built the right reply but returned nothing usable would still satisfy a bare {@code verify}.
     */
    @Test
    void weekendsOnlySubcommand_whenActionMissing_showsSummary() {
        ChatInputInteractionEvent event = weekendsOnlyEvent(Optional.empty(), Optional.empty());
        when(configService.weekendsOnlySummary("2")).thenReturn("weekends-summary");

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("weekends-summary");
    }

    @Test
    void weekendsOnlySubcommand_whenSetEnabled_storesAndConfirms() {
        ChatInputInteractionEvent event = weekendsOnlyEvent(Optional.of(stringOption("set")), Optional.of(booleanOption(true)));

        run(event);

        verify(configService).setWeekendsOnlyDefault("2", true);
        verify(event.reply().withEphemeral(true)).withContent("Weekends-only default enabled.");
    }

    @Test
    void weekendsOnlySubcommand_whenSetDisabled_storesAndConfirms() {
        ChatInputInteractionEvent event = weekendsOnlyEvent(Optional.of(stringOption("set")), Optional.of(booleanOption(false)));

        run(event);

        verify(configService).setWeekendsOnlyDefault("2", false);
        verify(event.reply().withEphemeral(true)).withContent("Weekends-only default disabled.");
    }

    @Test
    void weekendsOnlySubcommand_whenSetWithoutEnabled_asksForIt() {
        ChatInputInteractionEvent event = weekendsOnlyEvent(Optional.of(stringOption("set")), Optional.empty());

        run(event);

        verify(configService, org.mockito.Mockito.never()).setWeekendsOnlyDefault(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean());
        verify(event.reply().withEphemeral(true)).withContent("Missing enabled option.");
    }

    @Test
    void weekendsOnlySubcommand_whenActionUnknown_repliesWithUnknownAction() {
        ChatInputInteractionEvent event = weekendsOnlyEvent(Optional.of(stringOption("unexpected")), Optional.empty());

        run(event);

        verify(event.reply().withEphemeral(true)).withContent("Unknown action");
    }

    private ChatInputInteractionEvent weekendsOnlyEvent(Optional<ApplicationCommandInteractionOption> action,
                                                        Optional<ApplicationCommandInteractionOption> enabled) {
        PermissionSet perms = PermissionSet.none();
        ApplicationCommandInteractionOption sub = mock(ApplicationCommandInteractionOption.class);
        when(sub.getName()).thenReturn("weekends-only");
        when(sub.getOption("action")).thenReturn(action);
        when(sub.getOption("enabled")).thenReturn(enabled);
        when(permissionService.isAdmin(perms)).thenReturn(true);
        return baseEvent(perms, Optional.of(Snowflake.of("1")), List.of(sub));
    }

    private void run(ChatInputInteractionEvent event) {
        Mono<Void> result = handler.handle(event);
        assertThat(result).isNotNull();

        AtomicReference<Throwable> error = new AtomicReference<>();
        result.subscribe(ignored -> {
        }, error::set);
        assertThat(error.get()).isNull();
    }

    private ChatInputInteractionEvent baseEvent(PermissionSet perms,
                                                Optional<Snowflake> guildId,
                                                List<ApplicationCommandInteractionOption> options) {
        ChatInputInteractionEvent event = mock(ChatInputInteractionEvent.class, RETURNS_DEEP_STUBS);
        Member member = mock(Member.class);
        when(member.getBasePermissions()).thenReturn(Mono.just(perms));

        when(event.getInteraction().getMember()).thenReturn(Optional.of(member));
        when(event.getInteraction().getGuildId()).thenReturn(guildId);
        when(event.getInteraction().getChannelId()).thenReturn(Snowflake.of("2"));
        when(event.getOptions()).thenReturn(options);
        return event;
    }

    private ApplicationCommandInteractionOption stringOption(String value) {
        ApplicationCommandInteractionOption option = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue optionValue = mock(ApplicationCommandInteractionOptionValue.class);
        when(option.getValue()).thenReturn(Optional.of(optionValue));
        when(optionValue.asString()).thenReturn(value);
        return option;
    }

    private ApplicationCommandInteractionOption booleanOption(boolean value) {
        ApplicationCommandInteractionOption option = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue optionValue = mock(ApplicationCommandInteractionOptionValue.class);
        when(option.getValue()).thenReturn(Optional.of(optionValue));
        when(optionValue.asBoolean()).thenReturn(value);
        return option;
    }

    private ApplicationCommandInteractionOption longOption(long value) {
        ApplicationCommandInteractionOption option = mock(ApplicationCommandInteractionOption.class);
        ApplicationCommandInteractionOptionValue optionValue = mock(ApplicationCommandInteractionOptionValue.class);
        when(option.getValue()).thenReturn(Optional.of(optionValue));
        when(optionValue.asLong()).thenReturn(value);
        return option;
    }
}






