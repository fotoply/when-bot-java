package dev.fotoply.discord.e2e;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.store.Poll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Closing a poll with its button and bringing it back with the admin-only "Reopen poll" message command.
 */
@Timeout(5)
class ReopenPollFlowTest extends ScenarioTest {

    @Test
    void reopenPoll_contextMenu_whenClosed_reopensAndRefreshesMessage() {
        bot.start();
        FakeChannel channel = guild.textChannel("93101");
        String creatorId = "93103";
        Poll poll = createPollThroughWhenFlow(discord.user(creatorId), channel, day(2), day(3));
        FakeMessage pollMessage = messageOf(poll);
        String openContent = pollMessage.content();

        InteractionHandle close = clickPollButton(creatorId, poll, InteractionIds.CLOSE_PREFIX);

        assertThat(close.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).isClosed()).isTrue();
        assertThat(pollMessage.content()).startsWith("Poll (closed)\n");
        assertThat(pollMessage.components()).as("a closed poll has no buttons").isEmpty();

        guild.member("93104").asAdmin();
        InteractionHandle reopen = discord.user("93104").in(channel).messageCommand("Reopen poll", pollMessage).emit();

        assertAnsweredAfterDeferral(reopen, "Poll reopened.");
        Poll reopened = stored(poll);
        assertThat(reopened.isClosed()).isFalse();
        assertThat(reopened.getMessageId()).isEqualTo(pollMessage.id());
        assertThat(channel.messages()).containsExactly(pollMessage);
        assertThat(pollMessage.content()).startsWith("Poll\n").isEqualTo(openContent);
        assertThat(pollMessage.button(InteractionIds.TOGGLE_PREFIX, ":" + day(2))).isNotNull();
        assertThat(pollMessage.button(InteractionIds.TOGGLE_PREFIX, ":" + day(3))).isNotNull();
        assertThat(pollMessage.button(InteractionIds.CLOSE_PREFIX)).isNotNull();
        assertThat(pollMessage.files()).as("the closed poll's grid image is gone again").isEmpty();
    }

    @Test
    void reopenPoll_contextMenu_requiresAdminPermissions() {
        bot.start();
        FakeChannel channel = guild.textChannel("95032");
        String creatorId = "95031";
        Poll poll = createPollThroughWhenFlow(discord.user(creatorId), channel, day(2), day(2));
        FakeMessage pollMessage = messageOf(poll);
        clickPollButton(creatorId, poll, InteractionIds.CLOSE_PREFIX);
        int revisionsBefore = pollMessage.history().size();

        InteractionHandle reopenNonAdmin = discord.user("95034").in(channel).messageCommand("Reopen poll", pollMessage).emit();

        assertRepliedEphemerally(reopenNonAdmin, "Only admins can reopen polls.");
        assertThat(stored(poll).isClosed()).as("the poll stays closed").isTrue();
        assertThat(pollMessage.history()).as("the poll message was not touched").hasSize(revisionsBefore);
    }

    @Test
    void reopenPoll_contextMenu_whenAlreadyOpen_refreshesAndReplies() {
        bot.start();
        FakeChannel channel = guild.textChannel("95042");
        Poll poll = createPollThroughWhenFlow(discord.user("95041"), channel, day(2), day(2));
        FakeMessage pollMessage = messageOf(poll);
        int revisionsBefore = pollMessage.history().size();

        guild.member("95044").asAdmin();
        InteractionHandle reopen = discord.user("95044").in(channel).messageCommand("Reopen poll", pollMessage).emit();

        assertAnsweredAfterDeferral(reopen, "Poll is already open. Poll message refreshed.");
        assertThat(stored(poll).isClosed()).isFalse();
        assertThat(stored(poll).getViewMode()).isEqualTo(Poll.ViewMode.LIST);
        assertThat(pollMessage.history()).as("the poll message was refreshed").hasSize(revisionsBefore + 1);
        assertThat(pollMessage.history().getLast().change()).isEqualTo("edited");
        assertThat(pollMessage.content()).startsWith("Poll\n");
        assertThat(pollMessage.button(InteractionIds.CLOSE_PREFIX)).isNotNull();
    }

    @Test
    void reopenPoll_contextMenu_inADirectMessage_isRefusedAsAdminOnly() {
        bot.start();
        FakeChannel dm = discord.dmChannel("97041");
        FakeMessage message = dm.userMessage("97042", "just a message");

        InteractionHandle reopen = discord.user("97042").in(dm).messageCommand("Reopen poll", message).emit();

        assertRepliedEphemerally(reopen, "Only admins can reopen polls.");
        assertThat(dm.messages()).containsExactly(message);
    }

    @Test
    void reopenPoll_contextMenu_whenTargetIsNotPoll_repliesExplicitError() {
        bot.start();
        FakeChannel channel = guild.textChannel("97032");
        FakeMessage notAPoll = channel.userMessage("97033", "just a message");
        int openPollsBefore = pollStore().openPolls().size();

        guild.member("97031").asAdmin();
        InteractionHandle reopen = discord.user("97031").in(channel).messageCommand("Reopen poll", notAPoll).emit();

        assertRepliedEphemerally(reopen, "Selected message is not a poll.");
        assertThat(pollStore().openPolls()).hasSize(openPollsBefore);
        assertThat(channel.messages()).containsExactly(notAPoll);
        assertThat(notAPoll.history()).hasSize(1);
    }
}
