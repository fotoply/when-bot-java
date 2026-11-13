package dev.fotoply.discord.e2e;

import dev.fotoply.discord.ChannelConfigKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;

/** The /config command end to end, as an administrator uses it in a channel. */
@Timeout(5)
class ConfigFlowTest extends ScenarioTest {

    private FakeUser admin;

    @BeforeEach
    void startBotWithAnAdministrator() {
        admin = discord.user("1001");
        guild.member(admin.id()).asAdmin();
        bot.start();
    }

    private InteractionHandle defaultRole(FakeChannel channel, String action, String roleId) {
        Interactions.SlashBuilder slash = admin.in(channel).slash("config").sub("default-role").option("action", action);
        if (roleId != null) {
            slash.roleOption("role", roleId);
        }
        return slash.emit();
    }

    private InteractionHandle reminders(FakeChannel channel, String action, Boolean enabled, Long intervalHours, String startTime) {
        Interactions.SlashBuilder slash = admin.in(channel).slash("config").sub("reminders").option("action", action);
        if (enabled != null) {
            slash.option("enabled", enabled);
        }
        if (intervalHours != null) {
            slash.option("interval_hours", intervalHours);
        }
        if (startTime != null) {
            slash.option("start_time", startTime);
        }
        return slash.emit();
    }

    private InteractionHandle ready(FakeChannel channel, String action, Boolean enabled, String delay) {
        Interactions.SlashBuilder slash = admin.in(channel).slash("config").sub("ready").option("action", action);
        if (enabled != null) {
            slash.option("enabled", enabled);
        }
        if (delay != null) {
            slash.option("delay", delay);
        }
        return slash.emit();
    }

    @Test
    void configDefaultRole_setShowAndClear_persistsAcrossSlashFlow() {
        guild.role("8888", "Raiders");
        FakeChannel channel = guild.textChannel("92011");

        assertRepliedEphemerally(defaultRole(channel, "set", "8888"), "Default role set to <@&8888>.");
        assertThat(pollStore().getChannelConfig("92011", ChannelConfigKeys.DEFAULT_ROLE)).contains("8888");

        assertRepliedEphemerally(defaultRole(channel, "show", null), "Default role: <@&8888>");

        assertRepliedEphemerally(defaultRole(channel, "clear", null), "Default role cleared.");
        assertThat(pollStore().getChannelConfig("92011", ChannelConfigKeys.DEFAULT_ROLE)).isEmpty();

        assertRepliedEphemerally(defaultRole(channel, "show", null), "Default role is not set.");
    }

    @Test
    void configDefaultRole_setToTheEveryoneRole_isRefusedAndStoresNothing() {
        guild.role(GUILD_ID, "@everyone");
        FakeChannel channel = guild.textChannel("92014");

        assertRepliedEphemerally(defaultRole(channel, "set", GUILD_ID),
                "@everyone cannot be the default role. Clear the default role to ask everyone who can see the channel.");

        assertThat(pollStore().getChannelConfig("92014", ChannelConfigKeys.DEFAULT_ROLE)).isEmpty();
    }

    @Test
    void configDefaultRole_whenTheStoredDefaultIsTheEveryoneRole_showsItAsNotSet() {
        FakeChannel channel = guild.textChannel("92015");
        pollStore().setChannelConfig("92015", ChannelConfigKeys.DEFAULT_ROLE, GUILD_ID);

        assertRepliedEphemerally(defaultRole(channel, "show", null), "Default role is not set.");
    }

    @Test
    void config_inADirectMessage_isRefused() {
        InteractionHandle config = admin.in(discord.dmChannel("92016")).slash("config").sub("default-role").option("action", "show").emit();

        assertRepliedEphemerally(config, "Admin only command.");
    }

    @Test
    void configReminders_setAndShow_persistsEnabledIntervalAndStartTime() {
        FakeChannel channel = guild.textChannel("92012");

        assertRepliedEphemerally(reminders(channel, "set", false, 12L, "08:00"), "Reminders config updated.");
        assertThat(pollStore().getChannelConfig("92012", ChannelConfigKeys.REMINDERS_ENABLED)).contains("false");
        assertThat(pollStore().getChannelConfig("92012", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).contains("12");
        assertThat(pollStore().getChannelConfig("92012", ChannelConfigKeys.REMINDERS_START_TIME)).contains("08:00");

        assertRepliedEphemerally(reminders(channel, "show", null, null, null),
                "Reminders config:\n- enabled: false\n- intervalHours: 12\n- startTime: 08:00");
    }

    @Test
    void configReady_setAndShow_persistsDelayParsingAndEnabledFlag() {
        FakeChannel channel = guild.textChannel("92013");

        assertRepliedEphemerally(ready(channel, "set", true, "5m"), "Ready config updated.");
        assertThat(pollStore().getChannelConfig("92013", ChannelConfigKeys.READY_ENABLED)).contains("true");
        assertThat(pollStore().getChannelConfig("92013", ChannelConfigKeys.READY_DELAY_MS)).contains("300000");

        assertRepliedEphemerally(ready(channel, "show", null, null), "Ready config:\n- enabled: true\n- delayMs: 300000");
    }

    @Test
    void configReminders_setInvalidStartTime_returnsValidationErrorAndDoesNotPersistInvalidValue() {
        FakeChannel channel = guild.textChannel("92014");

        InteractionHandle invalidStart = reminders(channel, "set", true, 2L, "08:30");

        assertRepliedEphemerally(invalidStart, "Invalid start_time. Use HH:mm with minutes at 00, or clear.");
        assertThat(pollStore().getChannelConfig("92014", ChannelConfigKeys.REMINDERS_START_TIME)).isEmpty();
    }

    @Test
    void configReady_setInvalidDelay_returnsValidationError() {
        FakeChannel channel = guild.textChannel("92015");

        InteractionHandle invalidDelay = ready(channel, "set", true, "0");

        assertRepliedEphemerally(invalidDelay, "Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.");
        assertThat(pollStore().getChannelConfig("92015", ChannelConfigKeys.READY_DELAY_MS)).isEmpty();
    }

    /** The valid options were saved before the invalid one was rejected. */
    @Test
    void configReminders_whenOneOptionIsInvalid_appliesNoneOfThem() {
        FakeChannel channel = guild.textChannel("92021");

        InteractionHandle rejected = reminders(channel, "set", false, 6L, "08:30");

        assertRepliedEphemerally(rejected, "Invalid start_time. Use HH:mm with minutes at 00, or clear.");
        assertThat(pollStore().getChannelConfig("92021", ChannelConfigKeys.REMINDERS_ENABLED)).isEmpty();
        assertThat(pollStore().getChannelConfig("92021", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).isEmpty();
        assertThat(pollStore().getChannelConfig("92021", ChannelConfigKeys.REMINDERS_START_TIME)).isEmpty();
    }

    @Test
    void configReady_whenDelayIsInvalid_doesNotApplyTheEnabledFlag() {
        FakeChannel channel = guild.textChannel("92022");

        InteractionHandle rejected = ready(channel, "set", false, "soon");

        assertRepliedEphemerally(rejected, "Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.");
        assertThat(pollStore().getChannelConfig("92022", ChannelConfigKeys.READY_ENABLED)).isEmpty();
        assertThat(pollStore().getChannelConfig("92022", ChannelConfigKeys.READY_DELAY_MS)).isEmpty();
    }
}
