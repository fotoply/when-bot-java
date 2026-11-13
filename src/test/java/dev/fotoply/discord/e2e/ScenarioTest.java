package dev.fotoply.discord.e2e;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.MutableClock;
import dev.fotoply.discord.service.ReminderScheduler;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import dev.fotoply.discord.util.PollRender;
import discord4j.core.object.component.SelectMenu;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Base class of the end-to-end scenario tests. It owns the clock, the {@link FakeDiscord}, and the
 * {@link Bot} (not started: the test starts it once its world is set up), and after every test it
 * checks the invariants of {@link FakeDiscord#invariantViolations()} so that no test has to remember
 * to: every interaction answered exactly once, nothing posted into channels that do not exist,
 * nothing the fake does not model, no error dropped by Reactor, no handler that failed, no ERROR log.
 * <p>
 * A test that provokes one of these on purpose declares it where it happens (for example
 * {@code handle.expectNoInitialResponse("...")}) and keeps asserting the real expectation.
 */
public abstract class ScenarioTest {

    /** The guild every scenario runs in unless a test creates another one. */
    protected static final String GUILD_ID = "99001";

    /** What the ephemeral /when setup message says. */
    protected static final String SETUP_TEXT = "Select a date range";

    /** The bot's clock; tests move it instead of waiting. It starts at the real time. */
    protected MutableClock clock;
    protected FakeDiscord discord;
    protected Bot bot;
    /** {@link #GUILD_ID}. */
    protected FakeGuild guild;

    @BeforeEach
    void scenarioSetUp() {
        clock = new MutableClock();
        discord = new FakeDiscord();
        bot = new Bot(discord, clock);
        guild = discord.guild(GUILD_ID);
    }

    @AfterEach
    void scenarioTearDown() {
        List<String> violations;
        try {
            bot.stop();
            violations = discord.invariantViolations();
        } finally {
            try {
                bot.close();
            } finally {
                discord.close();
            }
        }
        if (!violations.isEmpty()) {
            throw new AssertionError("The scenario broke " + violations.size() + " invariant(s) nobody asked about:\n - "
                    + String.join("\n - ", violations));
        }
    }

    /** The bot's store; after a restart this is the reopened one. */
    protected PollStore pollStore() {
        return bot.pollStore();
    }

    /** The poll as the store holds it right now. */
    protected Poll stored(Poll poll) {
        return pollStore().findById(poll.getId()).orElseThrow();
    }

    /** An ISO date relative to today (UTC) on the bot's clock, so flows about "upcoming" or "past" dates stay that way. */
    protected String day(int offsetFromToday) {
        return dayDate(offsetFromToday).toString();
    }

    /** The same day as {@link #day}, for what the domain works with rather than what Discord sends. */
    protected LocalDate dayDate(int offsetFromToday) {
        return LocalDate.now(clock).plusDays(offsetFromToday);
    }

    protected static List<String> isoDates(List<LocalDate> dates) {
        return dates.stream().map(LocalDate::toString).toList();
    }

    /** Runs the hourly housekeeping now, as the scheduler does at the top of every hour. */
    protected void runHourlySweep() {
        bot.context().getBean(ReminderScheduler.class).runSweep();
    }

    // ---------------------------------------------------------------------------------------------
    // The /when setup flow
    // ---------------------------------------------------------------------------------------------

    /** The two menus of a setup message and the message they are on, as the bot rendered them. */
    protected record SetupMenus(FakeMessage message, SelectMenu first, SelectMenu last) {
        static SetupMenus of(FakeMessage message) {
            List<SelectMenu> menus = message.selectMenus();
            assertThat(menus).as("the setup message has a first-date and a last-date menu").hasSize(2);
            return new SetupMenus(message, menus.get(0), menus.get(1));
        }
    }

    /** Runs /when and returns the menus of the ephemeral setup message the bot replied with. */
    protected SetupMenus startSetup(FakeUser user, FakeChannel channel, String roleId, Boolean weekendsOnly) {
        Interactions.SlashBuilder slash = user.in(channel).slash("when");
        if (roleId != null) {
            slash.roleOption("role", roleId);
        }
        if (weekendsOnly != null) {
            slash.option("weekends_only", weekendsOnly);
        }
        InteractionHandle handle = slash.emit();
        assertThat(handle.initialResponse()).contains(InteractionHandle.Response.REPLY);
        assertThat(handle.isEphemeral()).isTrue();
        assertThat(handle.content()).isEqualTo(SETUP_TEXT);
        return SetupMenus.of(handle.message());
    }

    /** Selects in the first-date menu and returns the menus the bot re-rendered in answer. */
    protected SetupMenus selectInFirstMenu(FakeUser user, FakeChannel channel, SetupMenus menus, String... values) {
        InteractionHandle handle = user.in(channel).selects(menus.message(), menus.first(), values).emit();
        assertThat(handle.initialResponse()).contains(InteractionHandle.Response.EDIT);
        assertThat(handle.calls()).hasSize(1);
        assertThat(handle.content()).isEqualTo(SETUP_TEXT);
        return SetupMenus.of(menus.message());
    }

    protected InteractionHandle finishSetup(FakeUser user, FakeChannel channel, SetupMenus menus, String lastDate) {
        return user.in(channel).selects(menus.message(), menus.last(), lastDate).emit();
    }

    /** The bot acknowledged the last selection, posted the poll and removed the setup message. */
    protected void assertSetupFinished(InteractionHandle finish, SetupMenus menus) {
        assertThat(finish.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(finish.calls()).containsExactly("deferEdit", "deleteReply");
        assertThat(menus.message().isDeleted()).as("the setup message was removed").isTrue();
    }

    /** Runs the whole flow with real menus in a channel without other messages, and returns the poll the bot created. */
    protected Poll createPollThroughWhenFlow(FakeUser user, FakeChannel channel, String firstDate, String lastDate) {
        SetupMenus setup = startSetup(user, channel, null, null);
        SetupMenus afterFirst = selectInFirstMenu(user, channel, setup, firstDate);
        InteractionHandle finish = finishSetup(user, channel, afterFirst, lastDate);
        assertSetupFinished(finish, afterFirst);
        return pollStore().findByMessageId(onlyMessageIn(channel).id()).orElseThrow();
    }

    // ---------------------------------------------------------------------------------------------
    // Polls and their messages
    // ---------------------------------------------------------------------------------------------

    /**
     * A poll from before the scenario began: in the store, with its message in the channel as the bot renders a
     * fresh poll. For scenarios that need what /when cannot produce (dates that have passed, no guild on record).
     */
    protected Poll existingPoll(FakeChannel channel, String guildId, String creatorId, List<LocalDate> dates, Set<String> roleIds) throws Exception {
        Poll poll = pollStore().createPoll(channel.id(), guildId, creatorId, dates, roleIds);
        FakeMessage message = channel.botMessage(PollRender.buildContent(poll), PollRender.buildComponents(poll));
        pollStore().setMessageAndChannel(poll.getId(), channel.id(), message.id());
        return stored(poll);
    }

    /** The message of {@code poll} in the channel it lives in. */
    protected FakeMessage messageOf(Poll poll) {
        Poll current = stored(poll);
        return discord.channel(current.getChannelId()).message(current.getMessageId());
    }

    /** The user clicks the button of {@code isoDate} on the poll's message. */
    protected InteractionHandle vote(String userId, Poll poll, String isoDate) {
        FakeMessage message = messageOf(poll);
        return discord.user(userId).in(message.channel())
                .clicks(message, message.button(InteractionIds.TOGGLE_PREFIX, ":" + isoDate)).emit();
    }

    /** The user clicks the poll button whose custom id starts with {@code prefix} (toggle all, view, close). */
    protected InteractionHandle clickPollButton(String userId, Poll poll, String prefix) {
        FakeMessage message = messageOf(poll);
        return discord.user(userId).in(message.channel()).clicks(message, message.button(prefix)).emit();
    }

    /** The bot replied to {@code handle} once, with only {@code text}, visible to the user alone, and touched nothing else. */
    protected static void assertRepliedEphemerally(InteractionHandle handle, String text) {
        assertThat(handle.initialResponse()).contains(InteractionHandle.Response.REPLY);
        assertThat(handle.isEphemeral()).isTrue();
        assertThat(handle.content()).isEqualTo(text);
        assertThat(handle.calls()).hasSize(1);
    }

    /** The bot deferred an ephemeral reply to {@code handle} and then filled it in with {@code text}. */
    protected static void assertAnsweredAfterDeferral(InteractionHandle handle, String text) {
        assertThat(handle.initialResponse()).contains(InteractionHandle.Response.DEFER_REPLY);
        assertThat(handle.isEphemeral()).isTrue();
        assertThat(handle.calls()).containsExactly("deferReply (ephemeral)", "editReply: " + text);
        assertThat(handle.content()).isEqualTo(text);
    }

    /** A valid picture, as small as a PNG gets, for members whose avatar the bot will download. */
    protected static byte[] pngAvatar() {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(4, 4, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try {
            javax.imageio.ImageIO.write(image, "png", bytes);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    protected static FakeMessage onlyMessageIn(FakeChannel channel) {
        assertThat(channel.messages()).as("messages in channel " + channel.id()).hasSize(1);
        FakeMessage message = channel.messages().getFirst();
        assertThat(message.isFromBot()).isTrue();
        return message;
    }
}
