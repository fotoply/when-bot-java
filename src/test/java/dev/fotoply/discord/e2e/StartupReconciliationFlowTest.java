package dev.fotoply.discord.e2e;

import dev.fotoply.discord.store.Poll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the bot does with the polls it finds in its store when it connects: it closes those whose message is
 * gone, leaves alone those it cannot judge, and fills in the guild of old polls. The polls are seeded before
 * the bot starts, as they are on a real restart.
 */
@Timeout(5)
class StartupReconciliationFlowTest extends ScenarioTest {

    @Test
    void readyReconciliation_startup_closesPollWithoutMessageId() throws Exception {
        Poll orphan = pollStore().createPoll("95001", "95011", List.of(dayDate(2)), null);
        bot.start();

        discord.emitReady().awaitCompletion();

        Await.until("the poll without a message is closed", () -> stored(orphan).isClosed());
    }

    @Test
    void readyReconciliation_unknownMessageError_closesStalePoll() throws Exception {
        FakeChannel channel = guild.textChannel("95002");
        Poll stale = pollStore().createPoll("95002", GUILD_ID, "95012", List.of(dayDate(2)), null);
        pollStore().setMessageAndChannel(stale.getId(), "95002", "95003");
        bot.start();

        discord.emitReady().awaitCompletion();

        Await.until("the poll whose message is gone is closed", () -> stored(stale).isClosed());
        assertThat(channel.allMessages()).isEmpty();
    }

    @Test
    void readyReconciliation_pollWhoseMessageIsGone_removesItsReminderMessagesWhenItClosesIt() throws Exception {
        FakeChannel channel = guild.textChannel("95081");
        Poll stale = pollStore().createPoll("95081", GUILD_ID, "95082", List.of(dayDate(2)), null);
        pollStore().setMessageAndChannel(stale.getId(), "95081", "95083");
        FakeMessage first = channel.botMessage("Reminder: please respond to the poll above\n<@95085>", List.of());
        FakeMessage second = channel.botMessage("Reminder: please respond to the poll above\n<@95086>", List.of());
        pollStore().setReminderMessageIds(stale.getId(), List.of(first.id(), second.id()));
        bot.start();

        discord.emitReady().awaitCompletion();

        Await.untilAsserted(() -> {
            assertThat(stored(stale).isClosed()).isTrue();
            assertThat(first.isDeleted()).isTrue();
            assertThat(second.isDeleted()).isTrue();
        });
        assertThat(stored(stale).getReminderMessageIds()).isEmpty();
    }

    @Test
    void readyReconciliation_pollWhoseChannelIsGone_closesItWithoutTryingToRemoveItsReminder() throws Exception {
        FakeChannel channel = guild.textChannel("95091");
        Poll poll = existingPoll(channel, GUILD_ID, "95092", List.of(dayDate(2)), Set.of());
        FakeMessage reminder = channel.botMessage("Reminder: please respond to the poll above\n<@95095>", List.of());
        pollStore().setReminderMessageIds(poll.getId(), List.of(reminder.id()));
        channel.delete();
        bot.start();

        discord.emitReady().awaitCompletion();

        Await.until("the poll whose channel is gone is closed", () -> stored(poll).isClosed());
        assertThat(reminder.isDeleted()).as("a deleted channel has nothing left to remove").isFalse();
    }

    @Test
    void readyReconciliation_unexpectedFetchError_keepsPollOpen() throws Exception {
        FakeChannel channel = guild.textChannel("95004");
        Poll poll = existingPoll(channel, GUILD_ID, "95014", List.of(dayDate(2)), Set.of());
        channel.failMessageLookupWith(new RuntimeException("Gateway timeout"));
        bot.start();

        discord.emitReady().awaitCompletion();

        // The fake answers the lookups on the thread that subscribes, so once the ready handler has completed the
        // reconciliation of every poll is over and the poll can only have been left alone.
        assertThat(stored(poll).isClosed()).isFalse();
        assertThat(channel.messages()).hasSize(1);
    }

    @Test
    void readyReconciliation_pollWithoutGuild_learnsItFromItsChannel() throws Exception {
        FakeChannel channel = discord.guild("99007").textChannel("95061");
        Poll legacy = existingPoll(channel, null, "95062", List.of(dayDate(2)), Set.of());
        assertThat(legacy.getGuildId()).isNull();
        bot.start();

        discord.emitReady().awaitCompletion();

        Await.until("the poll has learned its guild", () -> stored(legacy).getGuildId() != null);
        Poll reconciled = stored(legacy);
        assertThat(reconciled.getGuildId()).isEqualTo("99007");
        assertThat(reconciled.isClosed()).isFalse();
    }

    @Test
    void readyReconciliation_pollThatKnowsItsGuild_keepsIt() throws Exception {
        FakeChannel channel = discord.guild("99009").textChannel("95071");
        Poll poll = existingPoll(channel, "99008", "95072", List.of(dayDate(2)), Set.of());
        bot.start();

        discord.emitReady().awaitCompletion();

        assertThat(stored(poll).getGuildId()).isEqualTo("99008");
        assertThat(stored(poll).isClosed()).isFalse();
    }
}
