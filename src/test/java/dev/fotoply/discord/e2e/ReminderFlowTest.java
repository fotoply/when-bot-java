package dev.fotoply.discord.e2e;

import dev.fotoply.discord.store.Poll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reminders end to end: the admin command {@code /remind now} and the hourly sweep that first closes polls
 * whose dates have passed and then reminds the people who have not answered.
 * <p>
 * The sweep subscribes without blocking, but nothing the fake offers hops threads: with every lookup and post
 * answered at once, the reminder part of a sweep has run to its end when {@code runHourlySweep()} returns. Only
 * redrawing the message of a poll the sweep closed is asynchronous, so scenarios about that wait for it.
 */
@Timeout(5)
class ReminderFlowTest extends ScenarioTest {

    private static final String UNKNOWN_SUBCOMMAND = "Unknown remind subcommand";

    // ---------------------------------------------------------------------------------------------
    // The /remind command
    // ---------------------------------------------------------------------------------------------

    @Test
    void remindCommand_unknownSubcommand_repliesWithExplicitError() {
        bot.start();
        FakeChannel channel = guild.textChannel("93401");
        guild.member("93402").asAdmin();

        InteractionHandle later = discord.user("93402").in(channel).slash("remind").sub("later").emit();

        assertRepliedEphemerally(later, UNKNOWN_SUBCOMMAND);
        assertThat(channel.allMessages()).isEmpty();
    }

    @Test
    void remindCommand_whenSubcommandMissing_repliesWithSameUnknownSubcommandError() {
        bot.start();
        FakeChannel channel = guild.textChannel("93404");
        guild.member("93405").asAdmin();

        InteractionHandle missingSub = discord.user("93405").in(channel).slash("remind").emit();

        assertRepliedEphemerally(missingSub, UNKNOWN_SUBCOMMAND);
        assertThat(channel.allMessages()).isEmpty();
    }

    @Test
    void remindCommand_inADirectMessage_isRefusedAsAdminOnly() {
        bot.start();
        FakeChannel dm = discord.dmChannel("93406");

        InteractionHandle remind = discord.user("93407").in(dm).slash("remind").sub("now").emit();

        assertRepliedEphemerally(remind, "Admin only command.");
        assertThat(dm.allMessages()).isEmpty();
    }

    @Test
    void remindCommand_whenNonAdmin_repliesAdminOnlyAndSkipsSweep() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("93411");
        channel.member("93414");
        Poll poll = createPollThroughWhenFlow(discord.user("93415"), channel, day(2), day(3));
        guild.member("93412");

        InteractionHandle remindNow = discord.user("93412").in(channel).slash("remind").sub("now").emit();

        assertRepliedEphemerally(remindNow, "Admin only command.");
        assertThat(channel.messages()).as("a sweep would have reminded the member who has not answered")
                .containsExactly(messageOf(poll));
        assertThat(stored(poll).getReminderMessageIds()).isEmpty();
        assertThat(stored(poll).getLastRemindedAt()).isNull();
    }

    @Test
    void remindNow_unscopedPoll_mentionsOnlyMissingChannelMember() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("90101");
        channel.member("10101");
        channel.member("10102");
        channel.member("10103");
        // The bot sits in its own channel and never answers a poll.
        channel.member(FakeDiscord.BOT_USER_ID).asBot();
        guild.member("90100").asAdmin();
        Poll poll = createPollThroughWhenFlow(discord.user("90198"), channel, day(2), day(2));
        vote("10101", poll, day(2));
        vote("10102", poll, day(2));

        InteractionHandle remindNow = discord.user("90100").in(channel).slash("remind").sub("now").emit();

        assertAnsweredAfterDeferral(remindNow, "Reminder sweep completed. Poll batches reminded: 1");
        FakeMessage reminder = onlyReminderIn(channel);
        assertReminderFor(reminder, poll, "<@10103>");
        assertThat(reminder.content()).doesNotContain("<@10101>").doesNotContain("<@10102>");
        assertThat(stored(poll).getReminderMessageIds()).containsExactly(reminder.id());
    }

    @Test
    void remindNow_pollInAnotherChannel_isNotReminded() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("90104");
        FakeChannel otherChannel = guild.textChannel("90105");
        channel.member("10401");
        otherChannel.member("10402");
        guild.member("90100").asAdmin();
        Poll poll = createPollThroughWhenFlow(discord.user("90198"), channel, day(2), day(2));
        Poll otherPoll = createPollThroughWhenFlow(discord.user("90198"), otherChannel, day(2), day(2));

        InteractionHandle remindNow = discord.user("90100").in(channel).slash("remind").sub("now").emit();

        assertAnsweredAfterDeferral(remindNow, "Reminder sweep completed. Poll batches reminded: 1");
        assertReminderFor(onlyReminderIn(channel), poll, "<@10401>");
        assertThat(otherChannel.messages()).containsExactly(messageOf(otherPoll));
        assertThat(stored(otherPoll).getReminderMessageIds()).isEmpty();
    }

    @Test
    void remindNow_roleScopedPoll_ignoresMembersWithoutRole() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("90102");
        guild.role("30201", "Players");
        channel.member("10201", "30201");
        channel.member("10202", "30201");
        channel.member("10203", "30201");
        channel.member("10204");
        guild.member("90100").asAdmin();
        FakeUser creator = discord.user("90198");
        SetupMenus setup = startSetup(creator, channel, "30201", null);
        SetupMenus afterFirst = selectInFirstMenu(creator, channel, setup, day(2));
        assertSetupFinished(finishSetup(creator, channel, afterFirst, day(2)), afterFirst);
        Poll poll = pollStore().findByMessageId(onlyMessageIn(channel).id()).orElseThrow();
        assertThat(poll.getRoleIds()).containsExactly("30201");
        vote("10201", poll, day(2));
        vote("10202", poll, day(2));

        InteractionHandle remindNow = discord.user("90100").in(channel).slash("remind").sub("now").emit();

        assertAnsweredAfterDeferral(remindNow, "Reminder sweep completed. Poll batches reminded: 1");
        FakeMessage reminder = onlyReminderIn(channel);
        assertReminderFor(reminder, poll, "<@10203>");
        assertThat(reminder.content()).doesNotContain("<@10204>");
        assertThat(stored(poll).getReminderMessageIds()).containsExactly(reminder.id());
    }

    @Test
    void remindNow_unscopedPoll_ignoresPeopleOutsidePollChannel() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("90103");
        FakeChannel otherChannel = guild.textChannel("90200");
        channel.member("10301");
        channel.member("10302");
        channel.member("10303");
        otherChannel.member("10399");
        guild.member("90100").asAdmin();
        Poll poll = createPollThroughWhenFlow(discord.user("90198"), channel, day(2), day(2));
        vote("10301", poll, day(2));
        vote("10302", poll, day(2));

        InteractionHandle remindNow = discord.user("90100").in(channel).slash("remind").sub("now").emit();

        assertAnsweredAfterDeferral(remindNow, "Reminder sweep completed. Poll batches reminded: 1");
        FakeMessage reminder = onlyReminderIn(channel);
        assertReminderFor(reminder, poll, "<@10303>");
        assertThat(reminder.content()).doesNotContain("<@10399>");
        assertThat(stored(poll).getReminderMessageIds()).containsExactly(reminder.id());
        assertThat(otherChannel.allMessages()).isEmpty();
    }

    @Test
    void remindNow_pollThatIsScopedToTheEveryoneRole_remindsEveryChannelMemberAndShowsNoRoleMention() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98061");
        channel.member("98063");
        channel.member("98064");
        guild.member("98062").asAdmin();
        // Polls from before @everyone was refused as a role carry the id of their guild.
        Poll poll = existingPoll(channel, GUILD_ID, "98065", List.of(dayDate(2)), Set.of(GUILD_ID));
        assertThat(poll.getRoleIds()).as("read back from the store, such a poll has no role").isEmpty();
        vote("98064", poll, day(2));

        discord.user("98062").in(channel).slash("remind").sub("now").emit();

        assertReminderFor(onlyReminderIn(channel), poll, "<@98063>");
        assertThat(messageOf(poll).content()).startsWith("Poll\n").doesNotContain("<@&");
    }

    @Test
    void remindNow_everyonePollWithoutGuildOnRecord_isReadAsRoleLessOnceTheBotLearnsItsGuild() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98066");
        channel.member("98067");
        guild.member("98068").asAdmin();
        Poll poll = existingPoll(channel, null, "98069", List.of(dayDate(2)), Set.of(GUILD_ID));
        assertThat(stored(poll).getRoleIds()).as("the guild is unknown, so the role id cannot be told from a real role").containsExactly(GUILD_ID);

        discord.emitReady().awaitCompletion();

        assertThat(stored(poll).getGuildId()).isEqualTo(GUILD_ID);
        assertThat(stored(poll).getRoleIds()).isEmpty();
        discord.user("98068").in(channel).slash("remind").sub("now").emit();
        assertReminderFor(onlyReminderIn(channel), stored(poll), "<@98067>");
    }

    @Test
    void remindNow_reminderThatNeededSeveralMessages_isRemovedCompletelyByTheNextReminder() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98091");
        for (int i = 0; i < 200; i++) {
            channel.member(Long.toString(1_000_000_000_000_000_000L + i));
        }
        guild.member("98092").asAdmin();
        Poll poll = createPollThroughWhenFlow(discord.user("98093"), channel, day(2), day(2));
        FakeMessage pollMessage = messageOf(poll);

        discord.user("98092").in(channel).slash("remind").sub("now").emit();
        List<FakeMessage> firstReminder = remindersIn(channel);
        assertThat(firstReminder).as("200 mentions do not fit into one message").hasSize(3);
        firstReminder.forEach(message -> assertThat(message.messageReference()).isPresent());

        discord.user("98092").in(channel).slash("remind").sub("now").emit();

        firstReminder.forEach(message -> assertThat(message.isDeleted())
                .as("message %s of the first reminder was removed by the next one", message.id()).isTrue());
        List<FakeMessage> secondReminder = remindersIn(channel);
        assertThat(secondReminder).hasSize(3).doesNotContainAnyElementsOf(firstReminder);
        assertThat(channel.messages()).hasSize(4).contains(pollMessage);
    }

    @Test
    void remindNow_whenOneMessageOfThePreviousReminderWasDeletedByHand_removesTheRestAndPostsTheNewReminder() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98101");
        channel.member("98105");
        guild.member("98102").asAdmin();
        Poll poll = createPollThroughWhenFlow(discord.user("98103"), channel, day(2), day(2));
        FakeMessage first = channel.botMessage("Reminder: please respond to the poll above\n<@98106>", List.of());
        FakeMessage gone = channel.botMessage("Reminder: please respond to the poll above\n<@98107>", List.of());
        FakeMessage last = channel.botMessage("Reminder: please respond to the poll above\n<@98108>", List.of());
        pollStore().setReminderMessageIds(poll.getId(), List.of(first.id(), gone.id(), last.id()));
        gone.markDeleted();

        InteractionHandle remindNow = discord.user("98102").in(channel).slash("remind").sub("now").emit();

        assertAnsweredAfterDeferral(remindNow, "Reminder sweep completed. Poll batches reminded: 1");
        assertThat(first.isDeleted()).isTrue();
        assertThat(last.isDeleted()).isTrue();
        FakeMessage reminder = onlyReminderIn(channel);
        assertReminderFor(reminder, poll, "<@98105>");
        assertThat(stored(poll).getReminderMessageIds()).containsExactly(reminder.id());
    }

    /**
     * Answering does not take the reminder down by itself: it stays until the next reminder that is due finds
     * nobody left to remind, and then every message of it goes.
     */
    @Test
    void hourlySweep_whenTheLastNonResponderHasAnswered_removesEveryMessageOfTheReminderAndPostsNothing() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("98111");
        for (int i = 0; i < 200; i++) {
            channel.member(Long.toString(1_000_000_000_000_000_000L + i));
        }
        guild.member("98112").asAdmin();
        Poll poll = createPollThroughWhenFlow(discord.user("98113"), channel, day(5), day(5));
        discord.user("98112").in(channel).slash("remind").sub("now").emit();
        List<FakeMessage> reminder = remindersIn(channel);
        assertThat(reminder).hasSize(3);

        for (int i = 0; i < 200; i++) {
            pollStore().toggleVote(poll.getId(), dayDate(5), Long.toString(1_000_000_000_000_000_000L + i));
        }
        assertThat(reminder).as("answering alone leaves the reminder in the channel")
                .noneSatisfy(message -> assertThat(message.isDeleted()).isTrue());

        clock.advance(Duration.ofDays(1));
        runHourlySweep();

        assertThat(reminder).allSatisfy(message -> assertThat(message.isDeleted()).isTrue());
        assertThat(remindersIn(channel)).isEmpty();
        assertThat(stored(poll).getReminderMessageIds()).isEmpty();
    }

    @Test
    void hourlySweep_pollWhoseDatesHaveAllPassed_removesEveryMessageOfItsReminder() throws Exception {
        FakeChannel channel = guild.textChannel("98121");
        channel.member("98125");
        Poll poll = existingPoll(channel, GUILD_ID, "98122", List.of(dayDate(0), dayDate(1)), Set.of());
        FakeMessage pollMessage = messageOf(poll);
        FakeMessage first = channel.botMessage("Reminder: please respond to the poll above\n<@98126>", List.of());
        FakeMessage second = channel.botMessage("Reminder: please respond to the poll above\n<@98127>", List.of());
        pollStore().setReminderMessageIds(poll.getId(), List.of(first.id(), second.id()));
        clock.advance(Duration.ofDays(3));
        bot.start();

        runHourlySweep();

        Await.untilAsserted(() -> {
            assertThat(stored(poll).isClosed()).isTrue();
            assertThat(first.isDeleted()).isTrue();
            assertThat(second.isDeleted()).isTrue();
            assertThat(pollMessage.content()).contains("Poll (closed)");
        });
        assertThat(stored(poll).getReminderMessageIds()).isEmpty();
    }

    // ---------------------------------------------------------------------------------------------
    // The hourly sweep: expiry first, then reminders
    // ---------------------------------------------------------------------------------------------

    @Test
    void hourlySweep_pollWhoseDatesHaveAllPassed_isClosedAndNobodyIsReminded() throws Exception {
        FakeChannel channel = guild.textChannel("96011");
        channel.member("96015");
        Poll poll = existingPoll(channel, GUILD_ID, "96012", List.of(dayDate(0), dayDate(1)), Set.of());
        FakeMessage pollMessage = messageOf(poll);
        FakeMessage reminder = channel.botMessage("Reminder: please respond to the poll above\n<@96015>", List.of());
        pollStore().setReminderMessageIds(poll.getId(), List.of(reminder.id()));
        clock.advance(Duration.ofDays(3));
        bot.start();

        runHourlySweep();

        Await.untilAsserted(() -> {
            assertThat(stored(poll).isClosed()).isTrue();
            assertThat(pollMessage.content()).contains("Poll (closed)");
            assertThat(reminder.isDeleted()).isTrue();
        });
        assertThat(stored(poll).getReminderMessageIds()).isEmpty();
        assertThat(channel.allMessages()).as("nothing was posted").containsExactly(pollMessage, reminder);
    }

    @Test
    void hourlySweep_pollWithUpcomingDates_staysOpenAndRemindsWhoHasNotAnswered() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("96021");
        channel.member("96023");
        // Its first date has passed, but there is still a date left to answer for.
        Poll poll = existingPoll(channel, GUILD_ID, "96022", List.of(dayDate(0), dayDate(2)), Set.of());
        clock.advance(Duration.ofDays(1));

        runHourlySweep();

        FakeMessage reminder = onlyReminderIn(channel);
        assertReminderFor(reminder, poll, "<@96023>");
        Poll reminded = stored(poll);
        assertThat(reminded.isClosed()).isFalse();
        assertThat(reminded.getReminderMessageIds()).containsExactly(reminder.id());
        assertThat(reminded.getLastRemindedAt()).isEqualTo(clock.millis());

        // The reminder is remembered on the poll, so the next sweep an hour later stays quiet.
        clock.advance(Duration.ofHours(1));
        runHourlySweep();
        assertThat(channel.allMessages()).containsExactly(messageOf(poll), reminder);
        assertThat(reminder.isDeleted()).isFalse();
    }

    @Test
    void hourlySweep_pollCreatedMomentsAgo_isNotRemindedYet() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("96031");
        channel.member("96033");
        guild.member("96035").asAdmin();
        Poll poll = existingPoll(channel, GUILD_ID, "96032", List.of(dayDate(5)), Set.of());

        runHourlySweep();

        assertThat(channel.messages()).containsExactly(messageOf(poll));
        assertThat(stored(poll).getLastRemindedAt()).isNull();

        // An admin asking for a reminder right now is a different matter.
        InteractionHandle remindNow = discord.user("96035").in(channel).slash("remind").sub("now").emit();
        assertAnsweredAfterDeferral(remindNow, "Reminder sweep completed. Poll batches reminded: 1");
        assertReminderFor(onlyReminderIn(channel), poll, "<@96033>");
    }

    @Test
    void hourlySweep_newPollCooldown_endsFiveMinutesAfterCreation() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("96051");
        channel.member("96053");
        Poll poll = existingPoll(channel, GUILD_ID, "96052", List.of(dayDate(5)), Set.of());

        clock.advance(Duration.ofMinutes(5).minusSeconds(1));
        runHourlySweep();
        assertThat(channel.messages()).containsExactly(messageOf(poll));
        assertThat(stored(poll).getLastRemindedAt()).isNull();

        clock.advance(Duration.ofSeconds(1));
        runHourlySweep();
        assertReminderFor(onlyReminderIn(channel), poll, "<@96053>");
        assertThat(stored(poll).getLastRemindedAt()).isEqualTo(clock.millis());
    }

    @Test
    void hourlySweep_pollOnItsLastDate_staysOpenAndIsClosedOnceTheNextUtcDayBegins() throws Exception {
        clock.set(Instant.parse("2026-04-20T09:00:00Z"));
        bot.start();
        FakeChannel channel = guild.textChannel("96061");
        Poll poll = existingPoll(channel, GUILD_ID, "96062", List.of(dayDate(0)), Set.of());
        FakeMessage pollMessage = messageOf(poll);
        int revisionsBefore = pollMessage.history().size();

        clock.set(Instant.parse("2026-04-20T23:00:00Z"));
        runHourlySweep();
        assertThat(stored(poll).isClosed()).isFalse();
        assertThat(pollMessage.history()).as("the poll message was left alone").hasSize(revisionsBefore);
        assertThat(pollMessage.content()).doesNotContain("Poll (closed)");

        clock.set(Instant.parse("2026-04-21T00:00:00Z"));
        runHourlySweep();
        Await.untilAsserted(() -> {
            assertThat(stored(poll).isClosed()).isTrue();
            assertThat(pollMessage.content()).contains("Poll (closed)");
        });
    }

    /**
     * The sweep a scenario sees is the one it runs itself: the scheduler's real timer never fires during a test, even
     * when the clock the bot starts on is a moment before the top of an hour (its initial delay is then a few hundred
     * milliseconds). Without {@code Bot}'s replacement of that timer the poll below was closed by a sweep nobody asked for.
     */
    @Test
    void hourlySweep_realTimerNeverFiresOnItsOwn_evenWhenTheBotStartsJustBeforeTheTopOfAnHour() throws Exception {
        clock.set(Instant.parse("2026-04-20T08:59:59.600Z"));
        FakeChannel channel = guild.textChannel("96091");
        Poll expired = existingPoll(channel, GUILD_ID, "96092", List.of(dayDate(-3)), Set.of());
        bot.start();

        // The real timer would have fired 400 ms after the start; 1500 ms is far past that.
        Await.staysFalse(Duration.ofMillis(1500), "an expired poll was closed although no sweep was run", () -> stored(expired).isClosed());

        runHourlySweep();
        Await.until("the sweep the scenario runs closes the expired poll", () -> stored(expired).isClosed());
    }

    /** Slots are anchored at the start time, so a 24 hour interval starting at 18:00 means 18:00 every day. */
    @Test
    void hourlySweep_withStartTime_remindsOncePerSlotAtTheStartTime() throws Exception {
        clock.set(Instant.parse("2026-04-20T09:00:00Z"));
        bot.start();
        FakeChannel channel = guild.textChannel("96072");
        channel.member("96074");
        guild.member("96071").asAdmin();
        InteractionHandle configure = discord.user("96071").in(channel).slash("config").sub("reminders")
                .option("action", "set").option("interval_hours", 24L).option("start_time", "18:00").emit();
        assertRepliedEphemerally(configure, "Reminders config updated.");
        Poll poll = existingPoll(channel, GUILD_ID, "96073", List.of(dayDate(5)), Set.of());
        FakeMessage pollMessage = messageOf(poll);

        clock.set(Instant.parse("2026-04-20T17:00:00Z"));
        runHourlySweep();
        assertThat(channel.messages()).containsExactly(pollMessage);

        clock.set(Instant.parse("2026-04-20T18:00:00Z"));
        runHourlySweep();
        FakeMessage firstReminder = onlyReminderIn(channel);
        assertReminderFor(firstReminder, poll, "<@96074>");
        assertThat(stored(poll).getLastRemindedAt()).isEqualTo(clock.millis());

        clock.set(Instant.parse("2026-04-20T18:30:00Z"));
        runHourlySweep();
        assertThat(channel.allMessages()).containsExactly(pollMessage, firstReminder);
        assertThat(firstReminder.isDeleted()).isFalse();

        clock.set(Instant.parse("2026-04-21T18:00:00Z"));
        runHourlySweep();
        assertThat(firstReminder.isDeleted()).as("the next day's reminder replaces the first one").isTrue();
        FakeMessage secondReminder = onlyReminderIn(channel);
        assertReminderFor(secondReminder, poll, "<@96074>");
        assertThat(channel.allMessages()).containsExactly(pollMessage, firstReminder, secondReminder);
        assertThat(stored(poll).getReminderMessageIds()).containsExactly(secondReminder.id());
    }

    /**
     * Regression: settings used to be looked up by guild and channel, and a failed guild lookup fell
     * back to the defaults - which sent reminders in channels that had switched them off.
     */
    @Test
    void hourlySweep_whenGuildLookupFails_stillHonoursDisabledReminders() throws Exception {
        bot.start();
        FakeChannel channel = guild.textChannel("96042");
        channel.member("96044");
        guild.member("96041").asAdmin();
        InteractionHandle disable = discord.user("96041").in(channel).slash("config").sub("reminders")
                .option("action", "set").option("enabled", false).emit();
        assertRepliedEphemerally(disable, "Reminders config updated.");
        Poll poll = existingPoll(channel, GUILD_ID, "96043", List.of(dayDate(5)), Set.of());
        clock.advance(Duration.ofDays(2));
        guild.failLookupWith(new RuntimeException("503 from Discord"));

        runHourlySweep();

        assertThat(channel.allMessages()).containsExactly(messageOf(poll));
        assertThat(stored(poll).getLastRemindedAt()).isNull();
    }

    // ---------------------------------------------------------------------------------------------
    // What reminders look like
    // ---------------------------------------------------------------------------------------------

    /** The reminders in the channel that have not been deleted, oldest first. */
    private static List<FakeMessage> remindersIn(FakeChannel channel) {
        List<FakeMessage> reminders = new ArrayList<>();
        for (FakeMessage message : channel.botMessages()) {
            if (message.content().startsWith("Reminder:")) {
                reminders.add(message);
            }
        }
        return reminders;
    }

    private static FakeMessage onlyReminderIn(FakeChannel channel) {
        List<FakeMessage> reminders = remindersIn(channel);
        assertThat(reminders).as("reminders in channel " + channel.id()).hasSize(1);
        return reminders.getFirst();
    }

    /** The reminder answers the poll's message and mentions exactly {@code mentions}. */
    private void assertReminderFor(FakeMessage reminder, Poll poll, String mentions) {
        assertThat(reminder.content()).isEqualTo("Reminder: please respond to the poll above\n" + mentions);
        assertThat(reminder.messageReference()).as("the reminder is a reply to the poll").get().satisfies(reference -> {
            assertThat(reference.messageId().get().asString()).isEqualTo(stored(poll).getMessageId());
            assertThat(reference.channelId().get().asString()).isEqualTo(poll.getChannelId());
        });
    }
}
