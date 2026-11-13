package dev.fotoply.discord.e2e;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.listeners.WhenSelectInteractionHandler;
import dev.fotoply.discord.listeners.WhenSetup;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.DateUtil;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.Button;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.component.TopLevelMessageComponent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static dev.fotoply.discord.TestDates.date;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The /when setup flow end to end: the slash command, the two select menus the bot keeps editing,
 * and the poll it posts once the last date is chosen.
 */
@Timeout(5)
class WhenSetupFlowTest extends ScenarioTest {

    /**
     * The scenarios about the weekends-only option run on a Wednesday: the weekend is Friday to Sunday, so on a Friday
     * (or Saturday, Sunday) the first dates on offer are weekend days anyway and a bot that ignored the option would
     * pass them. From a Wednesday the first dates on offer without the option are weekdays, whatever day the suite runs on.
     */
    private static final Instant A_WEDNESDAY = Instant.parse("2026-11-11T12:00:00Z");

    private void runOnAWednesday() {
        clock.set(A_WEDNESDAY);
    }

    private static final String POST_FAILED = "Could not post the poll in this channel. "
            + "Check that the bot can see it and send messages there, then run /when again.";
    private static final String EVERYONE_REFUSED = "@everyone cannot be used as the role. "
            + "Leave the role out to ask everyone who can see this channel.";

    @Test
    void highLevelWhenFlow_afterStartup_createsPollAndBuildsExpectedMessages() {
        bot.start();
        discord.emitReady().awaitCompletion();
        assertThat(pollStore().openPolls()).isEmpty();

        FakeUser user = discord.user("1001");
        String roleId = "777";
        String channelId = "9001";
        FakeChannel channel = guild.textChannel(channelId);
        List<String> upcoming = isoDates(bot.pollService().listUpcomingUtcDates(5));
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(1);

        SetupMenus setup = startSetup(user, channel, roleId, null);
        assertThat(setup.last().isDisabled()).isTrue();

        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, firstDate);
        assertThat(afterFirst.last().isDisabled()).isFalse();
        assertThat(afterFirst.last().getOptions()).extracting(SelectMenu.Option::getValue).contains(lastDate);

        InteractionHandle finish = finishSetup(user, channel, afterFirst, lastDate);
        assertSetupFinished(finish, afterFirst);

        FakeMessage posted = onlyMessageIn(channel);
        assertThat(posted.content())
                .startsWith("<@&" + roleId + ">\nPoll\n")
                .contains("Votes: (none)");

        List<TopLevelMessageComponent> pollRows = new ArrayList<>(posted.components());
        assertThat(pollRows).hasSize(2);
        assertThat(((Button) ((ActionRow) pollRows.getFirst()).getChildren().getFirst()).getCustomId())
                .startsWith(InteractionIds.TOGGLE_PREFIX)
                .endsWith(":" + firstDate);
        assertThat(((Button) ((ActionRow) pollRows.get(1)).getChildren().getFirst()).getCustomId())
                .startsWith(InteractionIds.TOGGLE_ALL_PREFIX);

        Poll createdPoll = pollStore().openPolls().stream()
                .filter(p -> channelId.equals(p.getChannelId()))
                .findFirst()
                .orElseThrow();
        assertThat(createdPoll.getRoleIds()).containsExactly(roleId);
        assertThat(createdPoll.getDates()).contains(date(firstDate), date(lastDate));
        assertThat(createdPoll.getMessageId()).isEqualTo(posted.id());
    }

    @Test
    void highLevelWhenFlow_withoutRoleOption_createsPollWithoutRoleMentionPrefix() {
        bot.start();
        discord.emitReady().awaitCompletion();

        FakeUser user = discord.user("1002");
        String channelId = "9002";
        FakeChannel channel = guild.textChannel(channelId);
        List<String> upcoming = isoDates(bot.pollService().listUpcomingUtcDates(5));
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(1);

        SetupMenus setup = startSetup(user, channel, null, null);

        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, firstDate);

        InteractionHandle finish = finishSetup(user, channel, afterFirst, lastDate);
        assertSetupFinished(finish, afterFirst);

        FakeMessage posted = onlyMessageIn(channel);
        assertThat(posted.content())
                .startsWith("Poll\n")
                .doesNotContain("<@&")
                .contains("Votes: (none)");

        Poll createdPoll = pollStore().openPolls().stream()
                .filter(p -> channelId.equals(p.getChannelId()))
                .findFirst()
                .orElseThrow();
        assertThat(createdPoll.getRoleIds()).isEmpty();
        assertThat(createdPoll.getDates()).contains(date(firstDate), date(lastDate));
    }

    @Test
    void highLevelWhenFlow_whenFirstSelectionIsEmpty_repliesWithValidationError() {
        bot.start();
        FakeUser user = discord.user("1003");
        FakeChannel channel = guild.textChannel("9003");

        SetupMenus setup = startSetup(user, channel, null, null);
        int revisionsBefore = setup.message().history().size();

        InteractionHandle firstSelect = user.in(channel)
                .forgedSelect(setup.message(), setup.first(), "an honest client never sends an empty selection").emit();

        assertRepliedEphemerally(firstSelect, "No selection received.");
        assertThat(setup.message().history()).as("the setup message was not edited").hasSize(revisionsBefore);
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenFirstSelectionIsInvalid_repliesWithValidationError() {
        bot.start();
        FakeUser user = discord.user("1004");
        FakeChannel channel = guild.textChannel("9004");

        SetupMenus setup = startSetup(user, channel, null, null);
        int revisionsBefore = setup.message().history().size();

        InteractionHandle firstSelect = user.in(channel)
                .forgedSelect(setup.message(), setup.first(), "the menu never offered this value", "not-a-date").emit();

        assertRepliedEphemerally(firstSelect, "That date is no longer available. Run /when again.");
        assertThat(setup.message().history()).as("the setup message was not edited").hasSize(revisionsBefore);
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenLastSelectionExceedsTwentyDayRange_repliesWithValidationError() {
        bot.start();
        FakeUser user = discord.user("1005");
        FakeChannel channel = guild.textChannel("9005");
        List<String> upcoming = isoDates(bot.pollService().listUpcomingUtcDates(30));
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(20);

        SetupMenus setup = startSetup(user, channel, null, null);

        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, firstDate);

        InteractionHandle lastSelect = user.in(channel)
                .forgedSelect(afterFirst.message(), afterFirst.last(),
                        "the last menu offers 20 dates, the 21st day is not among them", lastDate)
                .emit();

        assertRepliedEphemerally(lastSelect, "Range must be 1-20 days inclusive.");
        assertThat(channel.messages()).isEmpty();
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void whenFlow_reversedLastDate_repliesWithValidationError() {
        bot.start();
        FakeUser user = discord.user("1007");
        FakeChannel channel = guild.textChannel("9007");

        SetupMenus setup = startSetup(user, channel, null, null);
        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, day(3));
        assertThat(afterFirst.last().getOptions()).extracting(SelectMenu.Option::getValue).doesNotContain(day(2));

        InteractionHandle lastSelect = user.in(channel)
                .forgedSelect(afterFirst.message(), afterFirst.last(),
                        "the last menu starts at the first date, a date before it is not among the offered ones", day(2))
                .emit();

        assertRepliedEphemerally(lastSelect, "Last date must be on or after first date.");
        assertThat(channel.messages()).isEmpty();
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_exactlyTwentyDayRange_createsPollAndPersistsMessageId() {
        bot.start();

        List<String> upcoming = isoDates(bot.pollService().listUpcomingUtcDates(30));
        String firstDate = upcoming.getFirst();
        String lastDate = upcoming.get(19);
        FakeChannel channel = guild.textChannel("9006");

        Poll poll = createPollThroughWhenFlow(discord.user("1006"), channel, firstDate, lastDate);

        assertThat(poll.getDates()).hasSize(20);
        assertThat(poll.getMessageId()).isEqualTo(channel.lastMessage().id());
        assertThat(pollStore().findByMessageId(channel.lastMessage().id())).isPresent();
    }

    @Test
    void highLevelWhenFlow_whenLastSelectHasNoChannelContext_doesNotPersistPoll() {
        bot.start();
        FakeUser user = discord.user("95051");
        FakeChannel channel = guild.textChannel("95052");

        SetupMenus setup = startSetup(user, channel, null, null);

        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, day(2));

        // Discord4J never answers a channel lookup with an empty result, but the bot defends against it.
        channel.answerLookupsWithNothing();
        InteractionHandle lastSelect = finishSetup(user, channel, afterFirst, day(2));

        assertTold(lastSelect, afterFirst);
        assertThat(channel.messages()).isEmpty();
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenTheChannelCannotBeResolved_tellsTheUserAndCreatesNoPoll() {
        bot.start();
        FakeUser user = discord.user("95061");
        FakeChannel channel = guild.textChannel("95062");
        SetupMenus setup = startSetup(user, channel, null, null);
        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, day(2));

        channel.delete();
        InteractionHandle lastSelect = finishSetup(user, channel, afterFirst, day(2));

        assertTold(lastSelect, afterFirst);
        assertThat(pollStore().openPolls()).isEmpty();
    }

    /** The user was told, in the setup message itself, that no poll was posted, and the menus are gone. */
    private static void assertTold(InteractionHandle lastSelect, SetupMenus menus) {
        assertThat(lastSelect.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(lastSelect.calls()).containsExactly("deferEdit", "editReply: " + POST_FAILED);
        assertThat(menus.message().content()).isEqualTo(POST_FAILED);
        assertThat(menus.message().components()).as("the setup menus are gone").isEmpty();
        assertThat(menus.message().isDeleted()).isFalse();
    }

    @Test
    void highLevelWhenFlow_whenAPollIsCreated_logsNoWarningAboutAMissingChannel() {
        bot.start();
        FakeChannel channel = guild.textChannel("95071");

        List<String> warnings = warningsLoggedWhile(() ->
                createPollThroughWhenFlow(discord.user("95072"), channel, day(2), day(3)));

        assertThat(warnings).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenTheChannelLookupIsEmpty_logsTheWarningAboutAMissingChannel() {
        bot.start();
        FakeChannel channel = guild.textChannel("95073");
        FakeUser user = discord.user("95074");
        SetupMenus afterFirst = selectInFirstMenu(user, channel, startSetup(user, channel, null, null), day(2));
        channel.answerLookupsWithNothing();

        List<String> warnings = warningsLoggedWhile(() -> finishSetup(user, channel, afterFirst, day(2)));

        assertThat(warnings).containsExactly("Poll creation requires a guild text channel for user 95074");
    }

    private static List<String> warningsLoggedWhile(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(WhenSelectInteractionHandler.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            action.run();
        } finally {
            logger.detachAppender(logs);
        }
        return logs.list.stream()
                .filter(entry -> entry.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Test
    void highLevelWhenFlow_firstDateNavigation_updatesPagedMenuWithoutCreatingPoll() {
        bot.start();
        FakeUser user = discord.user("97041");
        FakeChannel channel = guild.textChannel("97042");

        SetupMenus setup = startSetup(user, channel, null, null);
        SetupMenus paged = selectInFirstMenu(user, channel, setup, InteractionIds.NAV_FIRST_NEXT);

        assertThat(paged.first().getCustomId()).isNotEqualTo(setup.first().getCustomId());
        assertThat(paged.first().getOptions().getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        assertThat(paged.last().isDisabled()).isTrue();
        assertThat(channel.messages()).isEmpty();
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenSetupMessageHasLegacyMenuIds_repliesThatTheSetupExpired() {
        bot.start();
        FakeUser user = discord.user("97051");
        FakeChannel channel = guild.textChannel("97053");

        for (String legacyId : List.of(InteractionIds.WHEN_FIRST, InteractionIds.WHEN_LAST)) {
            InteractionHandle select = user.in(channel)
                    .forgedSelect(legacyId, "a setup message from before the state moved into the ids", day(2))
                    .emit();

            assertRepliedEphemerally(select, "This setup has expired. Run /when again.");
        }
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenMenuIdWasTamperedWith_repliesThatTheSetupExpired() {
        bot.start();
        FakeUser user = discord.user("97052");
        FakeChannel channel = guild.textChannel("97054");
        SetupMenus setup = startSetup(user, channel, "777", null);
        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, day(2));

        List<String> tampered = List.of(
                afterFirst.first().getCustomId() + ":x",
                afterFirst.first().getCustomId().replace("777", "7x7"),
                afterFirst.last().getCustomId() + "0",
                afterFirst.last().getCustomId().substring(0, afterFirst.last().getCustomId().length() - 3),
                "when:last:777:9:" + day(2));
        for (String customId : tampered) {
            InteractionHandle select = user.in(channel)
                    .forgedSelect(customId, "a custom id that was changed after the bot rendered it", day(3))
                    .emit();

            assertRepliedEphemerally(select, "This setup has expired. Run /when again.");
        }
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenPollPostFails_rollsBackCreatedPoll() {
        bot.start();
        FakeUser user = discord.user("97061");
        FakeChannel channel = guild.textChannel("97062");

        SetupMenus setup = startSetup(user, channel, null, null);

        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, day(2));

        channel.failPostingWith(new RuntimeException("message post denied"));
        InteractionHandle lastSelect = finishSetup(user, channel, afterFirst, day(3));

        assertTold(lastSelect, afterFirst);
        assertThat(channel.messages()).isEmpty();
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_lastSelect_whenSelectionIsEmpty_repliesWithValidation() {
        bot.start();
        FakeUser user = discord.user("98011");
        FakeChannel channel = guild.textChannel("98012");

        SetupMenus setup = startSetup(user, channel, null, null);

        String firstDate = isoDates(bot.pollService().listUpcomingUtcDates(3)).getFirst();
        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, firstDate);

        InteractionHandle lastSelect = user.in(channel)
                .forgedSelect(afterFirst.message(), afterFirst.last(), "an honest client never sends an empty selection")
                .emit();

        assertRepliedEphemerally(lastSelect, "No selection received.");
        assertThat(channel.messages()).isEmpty();
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_deleteDeferredReplyFailure_stillPersistsPoll() {
        bot.start();
        FakeUser user = discord.user("98021");
        FakeChannel channel = guild.textChannel("98022");
        String firstDate = day(8);

        SetupMenus setup = startSetup(user, channel, null, null);

        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, firstDate);

        afterFirst.message().failDeletionWith(new RuntimeException("delete reply denied"));
        InteractionHandle lastSelect = finishSetup(user, channel, afterFirst, firstDate);

        assertThat(lastSelect.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(lastSelect.calls()).containsExactly("deferEdit", "deleteReply");
        FakeMessage posted = onlyMessageIn(channel);
        assertThat(pollStore().findByMessageId(posted.id())).isPresent();
    }

    @Test
    void highLevelWhenFlow_whenDefaultRoleConfigured_appliesRoleAndRetainsMentionAfterVoteRefresh() {
        String channelId = "98032";
        String roleId = "98039";
        String date = day(9);
        String voterId = "98035";
        pollStore().setChannelConfig(channelId, ChannelConfigKeys.DEFAULT_ROLE, roleId);
        bot.start();
        FakeUser creator = discord.user("98033");
        FakeChannel channel = guild.textChannel(channelId);

        SetupMenus setup = startSetup(creator, channel, null, null);

        SetupMenus afterFirst = selectInFirstMenu(creator, channel, setup, date);

        InteractionHandle finish = finishSetup(creator, channel, afterFirst, date);
        assertSetupFinished(finish, afterFirst);

        FakeMessage pollMessage = onlyMessageIn(channel);
        Poll poll = pollStore().findByMessageId(pollMessage.id()).orElseThrow();
        assertThat(poll.getRoleIds()).containsExactly(roleId);
        assertThat(pollMessage.content()).startsWith("<@&" + roleId + ">\nPoll\n");

        InteractionHandle vote = discord.user(voterId).in(channel)
                .clicks(pollMessage.button(InteractionIds.TOGGLE_PREFIX, ":" + date)).emit();

        assertThat(vote.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        Await.untilAsserted(() -> assertThat(pollMessage.history())
                .filteredOn(revision -> revision.change().equals("edited"))
                .extracting(FakeMessage.Revision::content)
                .anyMatch(content -> content.startsWith("<@&" + roleId + ">\nPoll\n")));
        assertThat(pollStore().findById(poll.getId()).orElseThrow().votersFor(date(date)))
                .contains(voterId);
        assertThat(pollMessage.content()).startsWith("<@&" + roleId + ">\nPoll\n").contains("<@" + voterId + ">");
    }

    @Test
    void highLevelWhenFlow_twoUsersInterleavedSelections_createIndependentPolls() {
        bot.start();
        List<String> dates = isoDates(bot.pollService().listUpcomingUtcDates(8));
        String firstDateA = dates.get(1);
        String lastDateA = dates.get(2);
        String firstDateB = dates.get(3);
        String lastDateB = dates.get(4);
        FakeUser userA = discord.user("98101");
        FakeUser userB = discord.user("98102");
        FakeChannel channelA = guild.textChannel("98111");
        FakeChannel channelB = guild.textChannel("98112");

        SetupMenus setupA = startSetup(userA, channelA, null, null);

        SetupMenus setupB = startSetup(userB, channelB, null, null);

        SetupMenus afterFirstA = selectInFirstMenu(userA, channelA, setupA, firstDateA);

        SetupMenus afterFirstB = selectInFirstMenu(userB, channelB, setupB, firstDateB);

        InteractionHandle finishA = finishSetup(userA, channelA, afterFirstA, lastDateA);
        InteractionHandle finishB = finishSetup(userB, channelB, afterFirstB, lastDateB);
        assertSetupFinished(finishA, afterFirstA);
        assertSetupFinished(finishB, afterFirstB);

        Poll pollA = pollStore().findByMessageId(onlyMessageIn(channelA).id()).orElseThrow();
        Poll pollB = pollStore().findByMessageId(onlyMessageIn(channelB).id()).orElseThrow();
        assertThat(pollA.getCreatorId()).isEqualTo("98101");
        assertThat(pollA.getChannelId()).isEqualTo("98111");
        assertThat(pollA.getDates()).containsExactly(date(firstDateA), date(lastDateA));
        assertThat(pollB.getCreatorId()).isEqualTo("98102");
        assertThat(pollB.getChannelId()).isEqualTo("98112");
        assertThat(pollB.getDates()).containsExactly(date(firstDateB), date(lastDateB));
        assertThat(pollStore().openPolls()).hasSize(2);
    }

    @Test
    void highLevelWhenFlow_whenMemberListCannotBeLoaded_stillPostsThePoll() {
        bot.start();
        FakeChannel channel = guild.textChannel("97101");
        channel.failMembersWith(new RuntimeException("member chunk timed out"));

        Poll poll = createPollThroughWhenFlow(discord.user("97102"), channel, day(2), day(3));

        assertThat(poll.getMessageId()).isEqualTo(channel.lastMessage().id());
        assertThat(poll.getGuildId()).isEqualTo(GUILD_ID);
        assertThat(channel.messages()).hasSize(1);
    }

    @Test
    void highLevelWhenFlow_twoSetupsBySameUserInSameChannel_stayIndependentWhenFinishedInOrder() {
        assertTwoParallelSetupsStayIndependent(true);
    }

    @Test
    void highLevelWhenFlow_twoSetupsBySameUserInSameChannel_stayIndependentWhenFinishedInReverseOrder() {
        assertTwoParallelSetupsStayIndependent(false);
    }

    private void assertTwoParallelSetupsStayIndependent(boolean finishFirstSetupFirst) {
        runOnAWednesday();
        bot.start();
        FakeUser user = discord.user("98201");
        FakeChannel channel = guild.textChannel("98202");

        SetupMenus setupA = startSetup(user, channel, "111", false);
        SetupMenus setupB = startSetup(user, channel, "222", true);
        SetupMenus pickedA = selectInFirstMenu(user, channel, setupA, day(2));
        String firstB = setupB.first().getOptions().getFirst().getValue();
        SetupMenus pickedB = selectInFirstMenu(user, channel, setupB, firstB);
        String lastB = pickedB.last().getOptions().get(2).getValue();

        InteractionHandle finishFirst;
        InteractionHandle finishSecond;
        FakeMessage postedByFirst;
        FakeMessage postedBySecond;
        if (finishFirstSetupFirst) {
            finishFirst = finishSetup(user, channel, pickedA, day(4));
            postedByFirst = channel.lastMessage();
            finishSecond = finishSetup(user, channel, pickedB, lastB);
            postedBySecond = channel.lastMessage();
        } else {
            finishFirst = finishSetup(user, channel, pickedB, lastB);
            postedByFirst = channel.lastMessage();
            finishSecond = finishSetup(user, channel, pickedA, day(4));
            postedBySecond = channel.lastMessage();
        }
        assertSetupFinished(finishFirst, finishFirstSetupFirst ? pickedA : pickedB);
        assertSetupFinished(finishSecond, finishFirstSetupFirst ? pickedB : pickedA);
        assertThat(channel.messages()).containsExactly(postedByFirst, postedBySecond);

        Poll pollA = pollStore().findByMessageId((finishFirstSetupFirst ? postedByFirst : postedBySecond).id()).orElseThrow();
        Poll pollB = pollStore().findByMessageId((finishFirstSetupFirst ? postedBySecond : postedByFirst).id()).orElseThrow();
        assertThat(pollA.getRoleIds()).containsExactly("111");
        assertThat(pollA.getDates()).containsExactly(dayDate(2), dayDate(3), dayDate(4));
        assertThat(pollB.getRoleIds()).containsExactly("222");
        assertThat(pollB.getDates()).hasSize(3).allSatisfy(date -> assertThat(DateUtil.isWeekend(date)).isTrue());
    }

    @Test
    void highLevelWhenFlow_weekendsOnly_isCarriedThroughPagingAndSelectionToTheCreatedPoll() {
        runOnAWednesday();
        bot.start();
        FakeUser user = discord.user("98211");
        FakeChannel channel = guild.textChannel("98212");

        SetupMenus setup = startSetup(user, channel, null, true);
        SetupMenus nextPage = selectInFirstMenu(user, channel, setup, InteractionIds.NAV_FIRST_NEXT);
        List<String> offered = nextPage.first().getOptions().stream().map(SelectMenu.Option::getValue)
                .filter(value -> !value.startsWith("__nav")).toList();
        assertThat(offered).isNotEmpty().allSatisfy(offeredDate -> assertThat(DateUtil.isWeekend(date(offeredDate))).isTrue());

        SetupMenus picked = selectInFirstMenu(user, channel, nextPage, offered.getFirst());
        assertThat(picked.last().getOptions()).extracting(SelectMenu.Option::getValue)
                .allSatisfy(lastOption -> assertThat(DateUtil.isWeekend(date(lastOption))).isTrue());
        String lastDate = picked.last().getOptions().get(3).getValue();

        InteractionHandle finish = finishSetup(user, channel, picked, lastDate);
        assertSetupFinished(finish, picked);

        Poll poll = pollStore().findByMessageId(onlyMessageIn(channel).id()).orElseThrow();
        assertThat(poll.getDates()).hasSize(4).startsWith(date(offered.getFirst())).endsWith(date(lastDate))
                .allSatisfy(date -> assertThat(DateUtil.isWeekend(date)).isTrue());
    }

    @Test
    void highLevelWhenFlow_whenExplicitRoleIsGiven_theChannelDefaultRoleDoesNotOverrideIt() {
        String channelId = "98222";
        pollStore().setChannelConfig(channelId, ChannelConfigKeys.DEFAULT_ROLE, "888");
        bot.start();
        FakeUser user = discord.user("98221");
        FakeChannel channel = guild.textChannel(channelId);

        SetupMenus setup = startSetup(user, channel, "777", null);
        SetupMenus picked = selectInFirstMenu(user, channel, setup, day(2));
        InteractionHandle finish = finishSetup(user, channel, picked, day(3));
        assertSetupFinished(finish, picked);

        FakeMessage posted = onlyMessageIn(channel);
        assertThat(posted.content()).startsWith("<@&777>\nPoll\n");
        assertThat(pollStore().findByMessageId(posted.id()).orElseThrow().getRoleIds()).containsExactly("777");
    }

    @Test
    void highLevelWhenFlow_whenNoRoleIsGivenAndNoDefaultExists_createsPollWithoutRole() {
        bot.start();
        FakeUser user = discord.user("98231");
        FakeChannel channel = guild.textChannel("98232");

        SetupMenus setup = startSetup(user, channel, null, null);
        SetupMenus picked = selectInFirstMenu(user, channel, setup, day(2));
        InteractionHandle finish = finishSetup(user, channel, picked, day(3));
        assertSetupFinished(finish, picked);

        FakeMessage posted = onlyMessageIn(channel);
        assertThat(posted.content()).startsWith("Poll\n").doesNotContain("<@&");
        assertThat(pollStore().findByMessageId(posted.id()).orElseThrow().getRoleIds()).isEmpty();
    }

    @Test
    @Timeout(15)
    void highLevelWhenFlow_whenSetupIsCompletedAfterARestart_keepsTheRoleAndTheWeekendsOnlyChoice() {
        runOnAWednesday();
        bot.start();
        FakeUser user = discord.user("98021");
        FakeChannel channel = guild.textChannel("98022");

        SetupMenus setup = startSetup(user, channel, "777", true);
        String firstDate = setup.first().getOptions().getFirst().getValue();
        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, firstDate);
        String lastDate = afterFirst.last().getOptions().get(2).getValue();

        // The menus on screen are all that is left of the setup; the new process has never seen it.
        bot.restart();
        InteractionHandle finish = finishSetup(user, channel, afterFirst, lastDate);
        assertSetupFinished(finish, afterFirst);

        FakeMessage posted = onlyMessageIn(channel);
        assertThat(posted.content()).startsWith("<@&777>\nPoll\n");
        Poll poll = pollStore().findByMessageId(posted.id()).orElseThrow();
        assertThat(poll.getRoleIds()).containsExactly("777");
        assertThat(poll.getDates()).hasSize(3).allSatisfy(date -> assertThat(DateUtil.isWeekend(date)).isTrue());
    }

    @Test
    void highLevelWhenFlow_whenPollPostFails_tellsTheUser() {
        bot.start();
        FakeUser user = discord.user("98041");
        FakeChannel channel = guild.textChannel("98042");
        SetupMenus setup = startSetup(user, channel, null, null);
        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, day(2));

        channel.failPostingWith(new RuntimeException("Missing Permissions"));
        InteractionHandle lastSelect = finishSetup(user, channel, afterFirst, day(3));

        assertThat(pollStore().openPolls()).isEmpty();
        assertTold(lastSelect, afterFirst);
        assertThat(afterFirst.message().content()).as("no exception text reaches the user").doesNotContain("Missing Permissions");
        assertThat(channel.messages()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_inADirectMessage_isRefused() {
        bot.start();

        InteractionHandle slashWhen = discord.user("98051").in(discord.dmChannel("98052")).slash("when").emit();

        assertRepliedEphemerally(slashWhen, "The /when command only works in a server.");
        assertThat(slashWhen.components()).as("no setup menus").isEmpty();
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenASetupSelectArrivesWithoutAGuild_createsNoPoll() {
        bot.start();
        FakeChannel dm = discord.dmChannel("98053");
        String firstId = new WhenSetup(null, false, 0, null).firstCustomId();
        String lastId = new WhenSetup(null, false, 0, dayDate(2)).lastCustomId();

        for (String customId : List.of(firstId, lastId)) {
            InteractionHandle select = discord.user("98054").in(dm)
                    .forgedSelect(customId, "a setup message from before /when was refused outside servers", day(2))
                    .emit();

            assertRepliedEphemerally(select, "The /when command only works in a server.");
        }
        assertThat(pollStore().openPolls()).isEmpty();
        assertThat(dm.messages()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_withTheEveryoneRole_isRefusedWithoutMenus() {
        bot.start();
        guild.role(GUILD_ID, "@everyone");

        InteractionHandle slashWhen = discord.user("98055").in(guild.textChannel("98056")).slash("when").roleOption("role", GUILD_ID).emit();

        assertRepliedEphemerally(slashWhen, EVERYONE_REFUSED);
        assertThat(slashWhen.components()).as("no setup menus").isEmpty();
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenASetupSelectCarriesTheEveryoneRole_createsNoPoll() {
        bot.start();
        FakeChannel channel = guild.textChannel("98057");
        String firstId = new WhenSetup(GUILD_ID, false, 0, null).firstCustomId();
        String lastId = new WhenSetup(GUILD_ID, false, 0, dayDate(2)).lastCustomId();

        for (String customId : List.of(firstId, lastId)) {
            InteractionHandle select = discord.user("98058").in(channel)
                    .forgedSelect(customId, "a setup whose role is @everyone, from before that was refused", day(2))
                    .emit();

            assertRepliedEphemerally(select, EVERYONE_REFUSED);
        }
        assertThat(pollStore().openPolls()).isEmpty();
        assertThat(channel.messages()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenTheChannelDefaultRoleIsTheEveryoneRole_createsThePollWithoutRole() {
        bot.start();
        FakeChannel channel = guild.textChannel("98059");
        pollStore().setChannelConfig(channel.id(), ChannelConfigKeys.DEFAULT_ROLE, GUILD_ID);

        Poll poll = createPollThroughWhenFlow(discord.user("98060"), channel, day(2), day(3));

        assertThat(poll.getRoleIds()).isEmpty();
        assertThat(onlyMessageIn(channel).content()).startsWith("Poll\n").doesNotContain("<@&");
    }

    @Test
    void highLevelWhenFlow_firstDateNavigation_afterAFirstDateWasPicked_keepsLastDateMenuUsable() {
        bot.start();
        FakeUser user = discord.user("98111");
        FakeChannel channel = guild.textChannel("98113");
        SetupMenus setup = startSetup(user, channel, null, null);
        SetupMenus picked = selectInFirstMenu(user, channel, setup, day(2));

        SetupMenus nextPage = selectInFirstMenu(user, channel, picked, InteractionIds.NAV_FIRST_NEXT);

        // The first menu still announces the chosen first date, so the last one must stay usable.
        assertThat(nextPage.first().getPlaceholder().orElse("")).startsWith("First date: ");
        assertThat(nextPage.first().getOptions().getFirst().getValue()).isEqualTo(InteractionIds.NAV_FIRST_PREV);
        assertThat(nextPage.last().isDisabled()).isFalse();
        assertThat(nextPage.last().getOptions().getFirst().getValue()).isEqualTo(day(2));

        // ...and going back shows the chosen date as the selected entry again.
        SetupMenus back = selectInFirstMenu(user, channel, nextPage, InteractionIds.NAV_FIRST_PREV);
        assertThat(back.first().getOptions()).filteredOn(SelectMenu.Option::isDefault)
                .extracting(SelectMenu.Option::getValue).containsExactly(day(2));
        assertThat(back.last().isDisabled()).isFalse();
        assertThat(channel.messages()).isEmpty();
        assertThat(pollStore().openPolls()).isEmpty();
    }

    @Test
    void highLevelWhenFlow_whenFirstSelectionIsNoLongerOnOffer_isRejected() {
        bot.start();
        FakeUser user = discord.user("98131");
        FakeChannel channel = guild.textChannel("98132");
        SetupMenus setup = startSetup(user, channel, null, null);
        int revisionsBefore = setup.message().history().size();

        InteractionHandle stale = user.in(channel)
                .forgedSelect(setup.message(), setup.first(), "yesterday is not among the dates the menu offers today", day(-1))
                .emit();

        assertRepliedEphemerally(stale, "That date is no longer available. Run /when again.");
        assertThat(setup.message().history()).as("the setup message was not edited").hasSize(revisionsBefore);
        assertThat(pollStore().openPolls()).isEmpty();
    }

    /** Regression: a setup message left open for days must not create a poll that starts in the past. */
    @Test
    void highLevelWhenFlow_whenLastDateMenuCarriesAFirstDateThatIsNoLongerOnOffer_createsNoPoll() {
        bot.start();
        FakeUser user = discord.user("98141");
        FakeChannel channel = guild.textChannel("98142");
        startSetup(user, channel, null, null);
        String yesterdaysLastMenuId = new WhenSetup(null, false, 0, dayDate(-1)).lastCustomId();

        InteractionHandle stale = user.in(channel)
                .forgedSelect(yesterdaysLastMenuId, "the id of a setup menu whose first date has passed", day(2))
                .emit();

        assertRepliedEphemerally(stale, "That date is no longer available. Run /when again.");
        assertThat(stale.calls()).noneMatch(call -> call.startsWith("deferEdit"));
        assertThat(channel.messages()).isEmpty();
        assertThat(pollStore().openPolls()).isEmpty();
    }
}
