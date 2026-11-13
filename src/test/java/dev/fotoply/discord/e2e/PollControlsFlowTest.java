package dev.fotoply.discord.e2e;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.DateUtil;
import dev.fotoply.discord.util.GridImageRenderer;
import dev.fotoply.discord.util.GridImageRenderer.RowProfile;
import dev.fotoply.discord.util.PollRender;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The buttons of a poll message end to end: voting, "toggle all", switching between list and grid view
 * and closing, with the message the bot keeps current and the replies it gives when a click cannot be honoured.
 */
@Timeout(5)
class PollControlsFlowTest extends ScenarioTest {

    private static final String VOTE_REJECTED = "Vote rejected. Poll may be closed or date invalid.";

    // ---------------------------------------------------------------------------------------------
    // Closing
    // ---------------------------------------------------------------------------------------------

    @Test
    void buttonClose_closeAction_whenRequesterIsNotCreatorAndNotAdmin_repliesWithAuthorizationError() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("93101");
        Poll poll = createPollThroughWhenFlow(discord.user("93102"), channel, day(2), day(3));
        FakeMessage pollMessage = messageOf(poll);
        int revisionsBefore = pollMessage.history().size();

        InteractionHandle close = clickPollButton("93103", poll, InteractionIds.CLOSE_PREFIX);

        assertRepliedEphemerally(close, "Only poll creator or admin can close this poll.");
        assertThat(stored(poll).isClosed()).isFalse();
        assertThat(pollMessage.history()).as("the poll message was not refreshed").hasSize(revisionsBefore);
        assertThat(pollMessage.buttons()).as("the poll still has its buttons").isNotEmpty();
    }

    @Test
    void buttonClose_closeAction_whenAdminClosesPoll_cancelsPendingReadyAndAttemptsRefresh() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("93111");
        Poll poll = createPollThroughWhenFlow(discord.user("93112"), channel, day(2), day(3));
        FakeMessage pollMessage = messageOf(poll);
        guild.member("93113").asAdmin();

        InteractionHandle close = clickPollButton("93113", poll, InteractionIds.CLOSE_PREFIX);

        assertThat(close.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(close.calls()).containsExactly("deferEdit");
        assertThat(stored(poll).isClosed()).isTrue();
        assertThat(pollMessage.content()).startsWith("Poll (closed)\n");
        assertThat(pollMessage.components()).as("a closed poll has no buttons").isEmpty();
    }

    @Test
    void pollControls_closePoll_thenLaterVotesAreRejected() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("93011");
        Poll poll = createPollThroughWhenFlow(discord.user("93013"), channel, day(2), day(3));
        FakeMessage pollMessage = messageOf(poll);

        InteractionHandle close = clickPollButton("93013", poll, InteractionIds.CLOSE_PREFIX);
        assertThat(close.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).isClosed()).isTrue();
        int revisionsAfterClose = pollMessage.history().size();

        InteractionHandle vote = discord.user("93014").in(channel)
                .forgedClick(InteractionIds.toggleDateId(poll.getId(), dayDate(2)),
                        "the closed poll's message has no buttons left, so this click comes from a client that still showed the old ones")
                .emit();

        assertRepliedEphemerally(vote, VOTE_REJECTED);
        assertThat(stored(poll).votersFor(dayDate(2))).doesNotContain("93014");
        assertThat(stored(poll).voters()).doesNotContain("93014");
        assertThat(pollMessage.history()).as("the closed poll message was not touched").hasSize(revisionsAfterClose);
    }

    @Test
    void pollControls_close_whenPollMissing_repliesNotFound() {
        bot.start();
        int beforeCount = pollStore().openPolls().size();

        InteractionHandle close = discord.user("95021").in(guild.textChannel("95022"))
                .forgedClick(InteractionIds.CLOSE_PREFIX + "missing-poll-id", "the poll behind the button was deleted")
                .emit();

        assertRepliedEphemerally(close, "Poll not found.");
        assertThat(pollStore().openPolls()).hasSize(beforeCount);
    }

    @Test
    void pollControls_close_whenAlreadyClosed_repliesExplicitError() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("97022");
        Poll poll = createPollThroughWhenFlow(discord.user("97021"), channel, day(2), day(2));
        FakeMessage pollMessage = messageOf(poll);

        InteractionHandle firstClose = clickPollButton("97021", poll, InteractionIds.CLOSE_PREFIX);
        assertThat(firstClose.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).isClosed()).isTrue();
        int revisionsAfterClose = pollMessage.history().size();

        InteractionHandle secondClose = discord.user("97021").in(channel)
                .forgedClick(InteractionIds.CLOSE_PREFIX + poll.getId(),
                        "the closed poll's message has no buttons left, so this click comes from a client that still showed the old ones")
                .emit();

        assertRepliedEphemerally(secondClose, "Poll is already closed.");
        assertThat(stored(poll).isClosed()).isTrue();
        assertThat(pollMessage.history()).as("the closed poll message was not touched").hasSize(revisionsAfterClose);
    }

    // ---------------------------------------------------------------------------------------------
    // Voting
    // ---------------------------------------------------------------------------------------------

    @Test
    void pollVoting_threePeopleAcrossFiveDays_starsOnlyDaysWithAllVoters() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("92001");
        Poll poll = createPollThroughWhenFlow(discord.user("92002"), channel, day(2), day(6));
        List<LocalDate> dates = poll.getDates();
        assertThat(dates).hasSize(5);

        List<InteractionHandle> votes = List.of(
                vote("1001", poll, dates.get(0).toString()),
                vote("1001", poll, dates.get(1).toString()),
                vote("1001", poll, dates.get(3).toString()),
                vote("1002", poll, dates.get(0).toString()),
                vote("1002", poll, dates.get(1).toString()),
                vote("1002", poll, dates.get(2).toString()),
                vote("1003", poll, dates.get(0).toString()),
                vote("1003", poll, dates.get(2).toString()),
                vote("1003", poll, dates.get(3).toString()),
                vote("1003", poll, dates.get(4).toString()));
        assertThat(votes).allSatisfy(vote -> assertThat(vote.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT));

        awaitMessageShowsStoredPoll(poll);
        String rendered = messageOf(poll).content();
        assertThat(rendered.split("⭐ ", -1).length - 1).isEqualTo(1);
        assertThat(rendered).contains("⭐ " + DateUtil.dayMonthLabel(dates.getFirst()));
        assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(1)));
        assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(2)));
        assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(3)));
        assertThat(rendered).doesNotContain("⭐ " + DateUtil.dayMonthLabel(dates.get(4)));
    }

    @Test
    void pollVoting_rapidMixedTogglesFromManyPeople_preservesConsistentFinalSelections() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98202");
        Poll poll = createPollThroughWhenFlow(discord.user("98201"), channel, day(2), day(2));

        String date = day(2);
        List<InteractionHandle> votes = List.of(
                vote("98211", poll, date),
                vote("98212", poll, date),
                vote("98211", poll, date),
                vote("98213", poll, date),
                vote("98213", poll, date),
                vote("98213", poll, date),
                vote("98214", poll, date),
                vote("98214", poll, date));
        assertThat(votes).allSatisfy(vote -> assertThat(vote.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT));

        Poll updated = stored(poll);
        assertThat(updated.votersFor(dayDate(2))).containsExactlyInAnyOrder("98212", "98213");
        assertThat(updated.voters()).containsExactlyInAnyOrder("98212", "98213");
        awaitMessageShowsStoredPoll(poll);
        assertThat(messageOf(poll).content()).contains("<@98212>", "<@98213>").doesNotContain("<@98211>", "<@98214>");
    }

    /** Regression: a failed member lookup aborted the whole refresh, so the vote never showed up. */
    @Test
    void pollVoting_whenMemberListCannotBeLoaded_stillRefreshesThePollMessage() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("92031");
        Poll poll = createPollThroughWhenFlow(discord.user("92032"), channel, day(5), day(5));
        channel.failMembersWith(new RuntimeException("member chunk timed out"));

        InteractionHandle vote = vote("92034", poll, day(5));

        assertThat(vote.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("<@92034>"));
        assertThat(stored(poll).voters()).containsExactly("92034");
        awaitMessageShowsStoredPoll(poll);
    }

    @Test
    void pollControls_toggleAll_thenSelectingNoneClearsRealDatesAndRefreshesMessage() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("93001");
        Poll poll = createPollThroughWhenFlow(discord.user("93003"), channel, day(2), day(4));
        String userId = "93004";
        FakeMessage pollMessage = messageOf(poll);

        InteractionHandle toggleAll = clickPollButton(userId, poll, InteractionIds.TOGGLE_ALL_PREFIX);

        assertThat(toggleAll.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        for (LocalDate date : poll.getDates()) {
            assertThat(stored(poll).votersFor(date)).contains(userId);
        }
        Await.untilAsserted(() -> assertThat(pollMessage.content()).contains("<@" + userId + ">")
                .doesNotContain("None of these dates:"));

        InteractionHandle none = discord.user(userId).in(channel).clicks(pollMessage,
                pollMessage.button(InteractionIds.TOGGLE_PREFIX, ":" + InteractionIds.TOGGLE_NONE_VALUE)).emit();

        assertThat(none.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        for (LocalDate date : poll.getDates()) {
            assertThat(stored(poll).votersFor(date)).doesNotContain(userId);
        }
        assertThat(stored(poll).getNoneVoters()).contains(userId);
        awaitMessageShowsStoredPoll(poll);
        assertThat(pollMessage.content()).contains("None of these dates: <@" + userId + ">");
    }

    @Test
    void pollControls_vote_forADate_withdrawsTheSameUsersNoneOfTheseDatesAnswer() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("93201");
        Poll poll = createPollThroughWhenFlow(discord.user("93202"), channel, day(2), day(3));
        String userId = "93203";
        FakeMessage pollMessage = messageOf(poll);

        InteractionHandle none = discord.user(userId).in(channel).clicks(pollMessage,
                pollMessage.button(InteractionIds.TOGGLE_PREFIX, ":" + InteractionIds.TOGGLE_NONE_VALUE)).emit();
        assertThat(none.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).getNoneVoters()).containsExactly(userId);
        Await.untilAsserted(() -> assertThat(pollMessage.content()).contains("None of these dates: <@" + userId + ">"));

        InteractionHandle vote = vote(userId, poll, day(2));

        assertThat(vote.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).getNoneVoters()).as("the date vote replaced the earlier none answer").isEmpty();
        assertThat(stored(poll).votersFor(dayDate(2))).containsExactly(userId);
        awaitMessageShowsStoredPoll(poll);
        assertThat(pollMessage.content()).doesNotContain("None of these dates:");
        assertThat(pollMessage.content()).contains("<@" + userId + ">");
    }

    @Test
    void pollControls_toggle_whenCustomIdIsMalformed_repliesWithValidationError() {
        bot.start();
        int beforeCount = pollStore().openPolls().size();

        InteractionHandle malformed = discord.user("95031").in(guild.textChannel("95032"))
                .forgedClick(InteractionIds.TOGGLE_PREFIX + "malformed", "a button id without the poll id and date parts, which the bot never renders")
                .emit();

        assertRepliedEphemerally(malformed, "Invalid vote action.");
        assertThat(pollStore().openPolls()).hasSize(beforeCount);
    }

    @Test
    void pollControls_toggle_whenDateIsNotADate_repliesRejected() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("97012");
        Poll poll = createPollThroughWhenFlow(discord.user("97011"), channel, day(2), day(3));
        int revisionsBefore = messageOf(poll).history().size();

        InteractionHandle garbledVote = discord.user("97014").in(channel)
                .forgedClick(InteractionIds.TOGGLE_PREFIX + poll.getId() + ":not-a-date", "the bot only renders buttons with a real date")
                .emit();

        assertRepliedEphemerally(garbledVote, VOTE_REJECTED);
        assertThat(stored(poll).voters()).isEmpty();
        assertThat(messageOf(poll).history()).as("the poll message was not refreshed").hasSize(revisionsBefore);
    }

    @Test
    void pollControls_toggle_whenDateIsInvalid_repliesRejected() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("97002");
        Poll poll = createPollThroughWhenFlow(discord.user("97001"), channel, day(2), day(3));
        Poll before = stored(poll);
        int revisionsBefore = messageOf(poll).history().size();

        InteractionHandle invalidDateVote = discord.user("97004").in(channel)
                .forgedClick(InteractionIds.toggleDateId(poll.getId(), dayDate(40)), "a real date that is not one of the poll's dates")
                .emit();

        assertRepliedEphemerally(invalidDateVote, VOTE_REJECTED);
        Poll after = stored(poll);
        assertThat(after.getDates()).allSatisfy(date -> assertThat(after.votersFor(date)).isEqualTo(before.votersFor(date)));
        assertThat(after.getNoneVoters()).isEqualTo(before.getNoneVoters());
        assertThat(after.voters()).isEmpty();
        assertThat(messageOf(poll).history()).as("the poll message was not refreshed").hasSize(revisionsBefore);
    }

    @Test
    void pollControls_toggleAll_whenPollMissing_repliesRejected() {
        bot.start();
        int beforeCount = pollStore().openPolls().size();

        InteractionHandle toggleMissing = discord.user("97011").in(guild.textChannel("97012"))
                .forgedClick(InteractionIds.TOGGLE_ALL_PREFIX + "missing-toggle-poll", "the poll behind the button was deleted")
                .emit();

        assertRepliedEphemerally(toggleMissing, "Toggle all rejected. Poll may be closed or missing.");
        assertThat(pollStore().openPolls()).hasSize(beforeCount);
    }

    // ---------------------------------------------------------------------------------------------
    // Switching between list and grid view
    // ---------------------------------------------------------------------------------------------

    @Test
    void pollViewToggle_openPoll_switchesContentBetweenListAndGridAndBackAgain() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("94001");
        String userId = "94003";
        Poll poll = createPollThroughWhenFlow(discord.user(userId), channel, day(2), day(4));
        FakeMessage pollMessage = messageOf(poll);

        InteractionHandle toGrid = clickPollButton(userId, poll, InteractionIds.VIEW_PREFIX);

        assertThat(toGrid.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).getViewMode()).isEqualTo(Poll.ViewMode.GRID);
        assertThat(pollMessage.content()).contains("Poll (grid view)");

        InteractionHandle toList = clickPollButton(userId, poll, InteractionIds.VIEW_PREFIX);

        assertThat(toList.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).getViewMode()).isEqualTo(Poll.ViewMode.LIST);
        assertThat(pollMessage.content()).contains("Poll\n").doesNotContain("Poll (grid view)");
        assertThat(pollMessage.history()).filteredOn(revision -> revision.change().equals("edited"))
                .extracting(FakeMessage.Revision::content)
                .hasSize(2)
                .satisfies(contents -> {
                    assertThat(contents.getFirst()).contains("Poll (grid view)");
                    assertThat(contents.getLast()).contains("Poll\n").doesNotContain("Poll (grid view)");
                });
    }

    @Test
    void pollViewToggle_whenPollIsClosed_returnsExplicitError() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("94011");
        String creatorId = "94013";
        Poll poll = createPollThroughWhenFlow(discord.user(creatorId), channel, day(2), day(3));
        FakeMessage pollMessage = messageOf(poll);

        InteractionHandle close = clickPollButton(creatorId, poll, InteractionIds.CLOSE_PREFIX);
        assertThat(close.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).isClosed()).isTrue();
        int revisionsAfterClose = pollMessage.history().size();

        InteractionHandle viewToggle = discord.user("94014").in(channel)
                .forgedClick(InteractionIds.VIEW_PREFIX + poll.getId(),
                        "the closed poll's message has no buttons left, so this click comes from a client that still showed the old ones")
                .emit();

        assertRepliedEphemerally(viewToggle, "Cannot toggle view for this poll.");
        assertThat(stored(poll).getViewMode()).isEqualTo(Poll.ViewMode.LIST);
        assertThat(stored(poll).isClosed()).isTrue();
        assertThat(pollMessage.history()).as("the closed poll message was not touched").hasSize(revisionsAfterClose);
    }

    @Test
    void pollViewToggle_gridMode_resolvesGuildAndUserProfiles_andAttachesGridImage() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("96002");
        byte[] memberAvatar = avatar(new Color(200, 40, 40));
        byte[] userAvatar = avatar(new Color(40, 40, 200));
        // A guild member shows with the name they have in the guild and their server avatar.
        FakeMember alpha = guild.member("96005").nicknamed("Alpha Team / Long Label").withAvatar(memberAvatar);
        // The second voter has left the guild, so the bot can only know the account behind the vote.
        FakeUser beta = discord.user("96006").named("Beta Person").withAvatar(userAvatar);
        Poll poll = createPollThroughWhenFlow(discord.user("96001"), channel, day(2), day(3));
        vote("96005", poll, day(2));
        vote("96006", poll, day(3));
        guild.removeMember("96006");

        InteractionHandle toGrid = clickPollButton("96001", poll, InteractionIds.VIEW_PREFIX);

        assertThat(toGrid.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).getViewMode()).isEqualTo(Poll.ViewMode.GRID);
        FakeMessage pollMessage = messageOf(poll);
        assertThat(pollMessage.content()).contains("Poll (grid view)");
        assertThat(discord.avatarDownloads()).containsExactlyInAnyOrder(
                alpha.toMember().getEffectiveAvatarUrl(), beta.toUser().getAvatarUrl());
        assertThat(pollMessage.fileNames()).containsExactly(PollRender.GRID_IMAGE_FILENAME);
        byte[] expectedImage = GridImageRenderer.render(stored(poll), List.of(
                new RowProfile("96005", "Alpha Team", memberAvatar),
                new RowProfile("96006", "Beta Person", userAvatar)));
        assertThat(pollMessage.files().getFirst().bytes()).as("the grid shows both voters with their names and pictures")
                .isEqualTo(expectedImage);
    }

    @Test
    void pollViewToggle_gridMode_withInvalidVoterId_fallsBackWithoutBreakingRefresh() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("97072");
        Poll poll = createPollThroughWhenFlow(discord.user("97071"), channel, day(2), day(3));
        // Discord ids are numeric, so no client can send this vote; it can only come from damaged data.
        assertThat(pollStore().toggleVote(poll.getId(), dayDate(2), "bad-user-id")).isTrue();

        InteractionHandle toGrid = clickPollButton("97071", poll, InteractionIds.VIEW_PREFIX);

        assertThat(toGrid.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).getViewMode()).isEqualTo(Poll.ViewMode.GRID);
        FakeMessage pollMessage = messageOf(poll);
        assertThat(pollMessage.content()).contains("Poll (grid view)");
        assertThat(pollMessage.fileNames()).containsExactly(PollRender.GRID_IMAGE_FILENAME);
        assertThat(pollMessage.files().getFirst().bytes()).as("the grid is drawn without profiles")
                .isEqualTo(GridImageRenderer.render(stored(poll), List.of()));
        assertThat(discord.avatarDownloads()).isEmpty();
    }

    @Test
    void pollViewToggle_fromGridBackToList_removesTheGridImageFromTheMessage() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("94201");
        String userId = "94202";
        Poll poll = createPollThroughWhenFlow(discord.user(userId), channel, day(2), day(3));
        FakeMessage pollMessage = messageOf(poll);
        assertThat(pollMessage.files()).isEmpty();

        clickPollButton(userId, poll, InteractionIds.VIEW_PREFIX);
        assertThat(pollMessage.fileNames()).containsExactly(PollRender.GRID_IMAGE_FILENAME);

        InteractionHandle toList = clickPollButton(userId, poll, InteractionIds.VIEW_PREFIX);

        assertThat(toList.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).getViewMode()).isEqualTo(Poll.ViewMode.LIST);
        assertThat(pollMessage.content()).doesNotContain("grid view");
        assertThat(pollMessage.files()).as("the list view carries no grid image").isEmpty();
    }

    // ---------------------------------------------------------------------------------------------
    // Known issues. Each test states the behaviour the bot should have and fails today; remove the
    // @Disabled together with the fix.
    // ---------------------------------------------------------------------------------------------

    @Test
    @Disabled("Known issue: a failed vote replies with the raw exception message from the store")
    void pollControls_toggle_whenStoreFails_doesNotShowInternalErrorDetailsToTheUser() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98011");
        Poll poll = createPollThroughWhenFlow(discord.user("98012"), channel, day(5), day(5));
        FakeMessage pollMessage = messageOf(poll);
        pollStore().close();

        InteractionHandle vote = discord.user("98013").in(channel)
                .clicks(pollMessage, pollMessage.button(InteractionIds.TOGGLE_PREFIX, ":" + day(5))).emit();

        assertThat(vote.initialResponse()).contains(InteractionHandle.Response.REPLY);
        assertThat(vote.isEphemeral()).isTrue();
        assertThat(vote.content())
                .doesNotContainIgnoringCase("database")
                .doesNotContainIgnoringCase("sql")
                .doesNotContainIgnoringCase("connection");
    }

    @Test
    void pollControls_closePoll_removesItsOutstandingReminderMessage() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98032");
        String creatorId = "98031";
        Poll poll = createPollThroughWhenFlow(discord.user(creatorId), channel, day(5), day(5));
        FakeMessage reminder = channel.botMessage("Please respond to the poll: <@98035>", List.of());
        pollStore().setReminderMessageIds(poll.getId(), List.of(reminder.id()));

        InteractionHandle close = clickPollButton(creatorId, poll, InteractionIds.CLOSE_PREFIX);

        assertThat(close.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).isClosed()).isTrue();
        Await.untilAsserted(() -> assertThat(reminder.isDeleted()).as("the reminder message was removed").isTrue());
    }

    @Test
    void pollControls_closePoll_clearsTheTrackedReminderAndRedrawsTheMessage() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98041");
        Poll poll = createPollThroughWhenFlow(discord.user("98042"), channel, day(5), day(5));
        FakeMessage reminder = channel.botMessage("Please respond to the poll: <@98045>", List.of());
        pollStore().setReminderMessageIds(poll.getId(), List.of(reminder.id()));

        clickPollButton("98042", poll, InteractionIds.CLOSE_PREFIX);

        Await.untilAsserted(() -> {
            assertThat(reminder.isDeleted()).isTrue();
            assertThat(messageOf(poll).content()).contains("Poll (closed)");
        });
        assertThat(stored(poll).getReminderMessageIds()).isEmpty();
        assertThat(channel.messages()).containsExactly(messageOf(poll));
    }

    @Test
    void pollControls_closePoll_removesEveryMessageOfAReminderThatNeededSeveral() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98051");
        for (int i = 0; i < 200; i++) {
            channel.member(Long.toString(1_000_000_000_000_000_000L + i));
        }
        guild.member("98052").asAdmin();
        Poll poll = createPollThroughWhenFlow(discord.user("98053"), channel, day(2), day(2));
        discord.user("98052").in(channel).slash("remind").sub("now").emit();
        List<FakeMessage> reminder = channel.botMessages().stream()
                .filter(message -> message.content().startsWith("Reminder:")).toList();
        assertThat(reminder).as("200 mentions do not fit into one message").hasSize(3);

        clickPollButton("98053", poll, InteractionIds.CLOSE_PREFIX);

        Await.untilAsserted(() -> {
            assertThat(reminder).allSatisfy(message -> assertThat(message.isDeleted()).isTrue());
            assertThat(messageOf(poll).content()).contains("Poll (closed)");
        });
        assertThat(stored(poll).getReminderMessageIds()).isEmpty();
        assertThat(channel.messages()).containsExactly(messageOf(poll));
    }

    @Test
    void pollControls_closePoll_whenTheReminderWasAlreadyDeletedByHand_stillClosesAndRedrawsThePoll() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98061");
        Poll poll = createPollThroughWhenFlow(discord.user("98062"), channel, day(5), day(5));
        FakeMessage reminder = channel.botMessage("Please respond to the poll: <@98065>", List.of());
        pollStore().setReminderMessageIds(poll.getId(), List.of(reminder.id()));
        reminder.markDeleted();

        InteractionHandle close = clickPollButton("98062", poll, InteractionIds.CLOSE_PREFIX);

        assertThat(close.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).isClosed()).isTrue();
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("Poll (closed)"));
        assertThat(stored(poll).getReminderMessageIds()).isEmpty();
    }

    @Test
    void pollControls_closePoll_whenOneOfSeveralReminderMessagesIsGone_removesTheOthersAndRedrawsThePoll() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98071");
        Poll poll = createPollThroughWhenFlow(discord.user("98072"), channel, day(5), day(5));
        FakeMessage first = channel.botMessage("Reminder: please respond to the poll above\n<@98075>", List.of());
        FakeMessage gone = channel.botMessage("Reminder: please respond to the poll above\n<@98076>", List.of());
        FakeMessage last = channel.botMessage("Reminder: please respond to the poll above\n<@98077>", List.of());
        pollStore().setReminderMessageIds(poll.getId(), List.of(first.id(), gone.id(), last.id()));
        gone.markDeleted();

        clickPollButton("98072", poll, InteractionIds.CLOSE_PREFIX);

        Await.untilAsserted(() -> {
            assertThat(first.isDeleted()).isTrue();
            assertThat(last.isDeleted()).isTrue();
            assertThat(messageOf(poll).content()).contains("Poll (closed)");
        });
        assertThat(stored(poll).isClosed()).isTrue();
        assertThat(stored(poll).getReminderMessageIds()).isEmpty();
    }

    @Test
    void pollControls_closePoll_whenTheReminderCannotBeDeleted_stillClosesAndRedrawsThePoll() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98081");
        Poll poll = createPollThroughWhenFlow(discord.user("98082"), channel, day(5), day(5));
        FakeMessage reminder = channel.botMessage("Please respond to the poll: <@98085>", List.of());
        reminder.failDeletionWith(DiscordRestError.missingPermissions());
        pollStore().setReminderMessageIds(poll.getId(), List.of(reminder.id()));

        InteractionHandle close = clickPollButton("98082", poll, InteractionIds.CLOSE_PREFIX);

        assertThat(close.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(stored(poll).isClosed()).isTrue();
        Await.untilAsserted(() -> assertThat(messageOf(poll).content()).contains("Poll (closed)"));
        assertThat(reminder.isDeleted()).isFalse();
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * Waits until the poll's message shows the poll as the store holds it now. Call it after the last vote,
     * so that only the refresh that follows that vote can satisfy it.
     */
    private void awaitMessageShowsStoredPoll(Poll poll) {
        FakeMessage message = messageOf(poll);
        String expected = PollRender.buildContent(stored(poll));
        Await.untilAsserted(() -> assertThat(message.content()).isEqualTo(expected));
    }

    /** A valid picture, as small as a PNG gets. */
    private static byte[] avatar(Color color) {
        BufferedImage image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < 4; x++) {
            for (int y = 0; y < 4; y++) {
                image.setRGB(x, y, color.getRGB());
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "png", bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }
}
