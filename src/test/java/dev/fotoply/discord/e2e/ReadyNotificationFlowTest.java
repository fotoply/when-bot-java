package dev.fotoply.discord.e2e;

import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.ReadyNotificationService;
import dev.fotoply.discord.store.Poll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The "everyone has responded" notification: once every member who can see the channel has voted, the creator
 * is told after the channel's quiet period.
 */
@Timeout(15)
class ReadyNotificationFlowTest extends ScenarioTest {

    private static final String QUIET_PERIOD_MS = "1000";
    /** For scenarios that only need the notification to be sent or not: the shorter, the quicker they run. */
    private static final String SHORT_QUIET_PERIOD_MS = "400";

    @Test
    void readyNotification_everyoneResponded_isSentOnceTheQuietPeriodIsOver() {
        FakeChannel channel = guild.textChannel("98061");
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.READY_DELAY_MS, QUIET_PERIOD_MS);
        channel.member("98064");
        channel.member("98065");
        bot.start();
        String creatorId = "98062";
        Poll poll = createPollThroughWhenFlow(discord.user(creatorId), channel, day(5), day(5));

        vote("98064", poll, day(5));
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("<@98064>"));
        // One and a half quiet periods: long enough for a notification that is wrongly going to be sent.
        Await.staysFalse(Duration.ofMillis(1500), "the creator is told while a member has not responded",
                () -> !allSetMessages(channel).isEmpty());
        long secondVoteAt = System.nanoTime();
        vote("98065", poll, day(5));

        Await.until("the creator is told that everyone has responded", () -> !allSetMessages(channel).isEmpty());
        long waitedMs = Duration.ofNanos(System.nanoTime() - secondVoteAt).toMillis();
        assertThat(waitedMs).as("the notification waits out the quiet period").isGreaterThanOrEqualTo(Long.parseLong(QUIET_PERIOD_MS));
        assertThat(allSetMessages(channel).getFirst().content()).isEqualTo("All set <@" + creatorId + "> everyone has responded.");
        Await.untilAsserted(() -> assertThat(stored(poll).getReadyNotifiedAt()).as("the notification is recorded").isNotNull());
        assertThat(allSetMessages(channel)).hasSize(1);
    }

    /**
     * Closing the poll voids a notification that is waiting out its quiet period. Three things in the bot make sure of
     * it (the close handler cancels the timer, the refresh that follows the close cancels it again for a closed poll,
     * and the timer itself checks that the poll is still open); the scenario holds as long as any one of them does,
     * so it only fails when all of them are gone.
     */
    @Test
    void readyNotification_pollClosedDuringTheQuietPeriod_isNeverSent() throws Exception {
        FakeChannel channel = guild.textChannel("98091");
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.READY_DELAY_MS, "2000");
        // The closed poll's message carries the grid image, which shows the voter's picture.
        channel.member("98094").withAvatar(pngAvatar());
        bot.start();
        String creatorId = "98092";
        Poll poll = createPollThroughWhenFlow(discord.user(creatorId), channel, day(5), day(5));

        vote("98094", poll, day(5));
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("<@98094>"));
        // The last member has responded, so the notification is armed; closing before that would prove nothing.
        Await.until("the notification is armed", () -> notificationIsArmed(poll));

        InteractionHandle close = clickPollButton(creatorId, poll, InteractionIds.CLOSE_PREFIX);

        assertThat(close.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).isClosed()).isTrue();
        // The quiet period is 2000 ms and was already running at the close, so the timer has fired well within this window.
        Await.staysFalse(Duration.ofMillis(2500), "the creator is told that everyone has responded on a closed poll",
                () -> !allSetMessages(channel).isEmpty());
        assertThat(stored(poll).getReadyNotifiedAt()).as("nothing was recorded as sent").isNull();
    }

    /** Whether a notification timer is pending for the poll; the service offers no accessor outside its package. */
    private boolean notificationIsArmed(Poll poll) {
        try {
            java.lang.reflect.Field pending = ReadyNotificationService.class.getDeclaredField("pending");
            pending.setAccessible(true);
            return ((Map<?, ?>) pending.get(bot.context().getBean(ReadyNotificationService.class))).containsKey(poll.getId());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void readyNotification_armedBeforeARestart_isStillSentAfterwards() {
        FakeChannel channel = guild.textChannel("98071");
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.READY_DELAY_MS, "1500");
        channel.member("98074");
        bot.start();
        Poll poll = createPollThroughWhenFlow(discord.user("98072"), channel, day(5), day(5));

        // The only eligible member answers, which arms the notification.
        vote("98074", poll, day(5));
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("<@98074>"));
        bot.restart();
        discord.emitReady().awaitCompletion();

        Await.until(Duration.ofSeconds(5), "the notification armed before the restart is sent", () -> !allSetMessages(channel).isEmpty());
    }

    @Test
    void readyNotification_disabledDuringItsQuietPeriod_isNotSent() {
        FakeChannel channel = guild.textChannel("98081");
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.READY_DELAY_MS, "1500");
        channel.member("98084");
        bot.start();
        Poll poll = createPollThroughWhenFlow(discord.user("98082"), channel, day(5), day(5));

        vote("98084", poll, day(5));
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("<@98084>"));
        guild.member("98086").asAdmin();
        InteractionHandle disable = discord.user("98086").in(channel).slash("config").sub("ready")
                .option("action", "set").option("enabled", false).emit();
        assertRepliedEphemerally(disable, "Ready config updated.");

        // Twice the quiet period: long enough for a notification that is still going to be sent.
        Await.staysFalse(Duration.ofSeconds(3), "the notification is sent after it was disabled", () -> !allSetMessages(channel).isEmpty());
    }

    @Test
    void readyNotification_creatorAlreadyToldBeforeARestart_isNotToldAgainAfterwards() {
        FakeChannel channel = guild.textChannel("98091");
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.READY_DELAY_MS, SHORT_QUIET_PERIOD_MS);
        channel.member("98094");
        bot.start();
        Poll poll = createPollThroughWhenFlow(discord.user("98092"), channel, day(5), day(5));
        vote("98094", poll, day(5));
        Await.until("the creator is told that everyone has responded", () -> !allSetMessages(channel).isEmpty());
        Await.untilAsserted(() -> assertThat(stored(poll).getReadyNotifiedAt()).as("the notification is recorded").isNotNull());

        bot.restart();
        discord.emitReady().awaitCompletion();

        // Two and a half quiet periods: long enough for a notification that is wrongly armed again by the restart.
        Await.staysFalse(Duration.ofMillis(1000), "the creator is told a second time after the restart",
                () -> allSetMessages(channel).size() > 1);
    }

    @Test
    void readyNotification_secondReadyEventWithoutARestart_doesNotNotifyAgain() {
        FakeChannel channel = guild.textChannel("98101");
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.READY_DELAY_MS, SHORT_QUIET_PERIOD_MS);
        channel.member("98104");
        bot.start();
        Poll poll = createPollThroughWhenFlow(discord.user("98102"), channel, day(5), day(5));
        vote("98104", poll, day(5));
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("<@98104>"));
        discord.emitReady().awaitCompletion();
        Await.until("the creator is told that everyone has responded", () -> !allSetMessages(channel).isEmpty());
        Await.untilAsserted(() -> assertThat(stored(poll).getReadyNotifiedAt()).as("the notification is recorded").isNotNull());

        discord.emitReady().awaitCompletion();

        // Two and a half quiet periods: long enough for a notification that is wrongly armed again by the second event.
        Await.staysFalse(Duration.ofMillis(1000), "the creator is told a second time after another ready event",
                () -> allSetMessages(channel).size() > 1);
    }

    @Test
    void readyNotification_channelWithReadyNotificationsDisabled_isNotNotifiedAfterARestart() {
        FakeChannel channel = guild.textChannel("98111");
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.READY_DELAY_MS, SHORT_QUIET_PERIOD_MS);
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.READY_ENABLED, "false");
        channel.member("98114");
        bot.start();
        Poll poll = createPollThroughWhenFlow(discord.user("98112"), channel, day(5), day(5));
        vote("98114", poll, day(5));
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("<@98114>"));

        bot.restart();
        discord.emitReady().awaitCompletion();

        // Two and a half quiet periods: long enough for a notification that is wrongly armed by the ready event.
        Await.staysFalse(Duration.ofMillis(1000), "the creator is told in a channel with ready notifications disabled",
                () -> !allSetMessages(channel).isEmpty());
    }

    @Test
    void readyNotification_closedPollAfterARestart_isNotNotified() throws Exception {
        FakeChannel channel = guild.textChannel("98121");
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.READY_DELAY_MS, SHORT_QUIET_PERIOD_MS);
        channel.member("98124");
        bot.start();
        Poll poll = createPollThroughWhenFlow(discord.user("98122"), channel, day(5), day(5));
        vote("98124", poll, day(5));
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("<@98124>"));
        // Closed in the store, as the startup cleanup closes polls, which leaves the message alone.
        assertThat(pollStore().closePoll(poll.getId())).isTrue();

        bot.restart();
        discord.emitReady().awaitCompletion();

        // Two and a half quiet periods: long enough for a notification that is wrongly armed for a closed poll.
        Await.staysFalse(Duration.ofMillis(1000), "the creator is told about a closed poll",
                () -> !allSetMessages(channel).isEmpty());
    }

    @Test
    void readyNotification_reEnabledAfterBeingDisabledDuringItsQuietPeriod_isSentAfterARestart() {
        FakeChannel channel = guild.textChannel("98131");
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.READY_DELAY_MS, SHORT_QUIET_PERIOD_MS);
        channel.member("98134");
        bot.start();
        Poll poll = createPollThroughWhenFlow(discord.user("98132"), channel, day(5), day(5));
        guild.member("98136").asAdmin();
        vote("98134", poll, day(5));
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("<@98134>"));
        InteractionHandle disable = discord.user("98136").in(channel).slash("config").sub("ready")
                .option("action", "set").option("enabled", false).emit();
        assertRepliedEphemerally(disable, "Ready config updated.");
        // Twice the quiet period: long enough for a notification that is still going to be sent.
        Await.staysFalse(Duration.ofMillis(800), "the notification is sent after it was disabled", () -> !allSetMessages(channel).isEmpty());
        InteractionHandle enable = discord.user("98136").in(channel).slash("config").sub("ready")
                .option("action", "set").option("enabled", true).emit();
        assertRepliedEphemerally(enable, "Ready config updated.");

        bot.restart();
        discord.emitReady().awaitCompletion();

        Await.until("the poll is notifiable again once ready notifications are enabled", () -> !allSetMessages(channel).isEmpty());
    }

    private static List<FakeMessage> allSetMessages(FakeChannel channel) {
        return channel.botMessages().stream().filter(message -> message.content().startsWith("All set")).toList();
    }
}
