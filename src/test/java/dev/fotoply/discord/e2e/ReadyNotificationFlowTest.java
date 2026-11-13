package dev.fotoply.discord.e2e;

import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.store.Poll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The "everyone has responded" notification: once every member who can see the channel has voted, the creator
 * is told after the channel's quiet period.
 */
@Timeout(15)
class ReadyNotificationFlowTest extends ScenarioTest {

    private static final String QUIET_PERIOD_MS = "1000";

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

    @Test
    @Disabled("Known issue: an \"everyone has responded\" notification waiting out its quiet period is lost on restart")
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
    @Disabled("Known issue: a notification already waiting out its quiet period is sent even if ready notifications get disabled meanwhile")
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

    private static List<FakeMessage> allSetMessages(FakeChannel channel) {
        return channel.botMessages().stream().filter(message -> message.content().startsWith("All set")).toList();
    }
}
