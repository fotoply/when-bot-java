package dev.fotoply.discord.e2e;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.PollRender;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** The /poll command end to end: listing the open polls of a guild and reposting a poll somewhere else. */
@Timeout(5)
class PollCommandFlowTest extends ScenarioTest {

    private static final String NO_PERMISSION = "You need permission to send messages in the destination channel.";

    /** The user may see and write in the channel, as the bot requires of a repost destination. */
    private static FakeChannel postableBy(FakeChannel channel, FakeUser user) {
        return channel.permissions(user.id(), PermissionSet.of(Permission.VIEW_CHANNEL, Permission.SEND_MESSAGES));
    }

    private InteractionHandle repost(FakeUser user, FakeChannel usedIn, String pollId, FakeChannel destination) {
        Interactions.SlashBuilder slash = user.in(usedIn).slash("poll").sub("repost").option("id", pollId);
        if (destination != null) {
            slash.channelOption("channel", destination);
        }
        return slash.emit();
    }

    @Test
    void pollList_afterTwoPollsCreated_rendersNewestFirst() {
        bot.start();
        FakeChannel olderChannel = guild.textChannel("91001");
        FakeChannel newerChannel = guild.textChannel("91002");

        Poll older = createPollThroughWhenFlow(discord.user("1001"), olderChannel, day(2), day(3));
        clock.advance(Duration.ofMillis(2));
        Poll newer = createPollThroughWhenFlow(discord.user("1002"), newerChannel, day(2), day(3));

        InteractionHandle list = discord.user("1003").in(olderChannel).slash("poll").sub("list").emit();

        assertRepliedEphemerally(list,
                "Open polls:\n- #" + newer.getId() + " in <#91002>\n- #" + older.getId() + " in <#91001>\n");
    }

    @Test
    void pollList_whenNoOpenPolls_returnsEmptyStateMessage() {
        bot.start();

        InteractionHandle list = discord.user("1001").in(guild.textChannel("9001")).slash("poll").sub("list").emit();

        assertRepliedEphemerally(list, "No open polls.");
    }

    @Test
    void pollList_onlyShowsPollsOfTheGuildTheCommandWasUsedIn() {
        bot.start();
        FakeChannel ourChannel = guild.textChannel("91011");
        FakeChannel theirChannel = discord.guild("99002").textChannel("91012");
        Poll ours = createPollThroughWhenFlow(discord.user("1001"), ourChannel, day(2), day(3));
        Poll theirs = createPollThroughWhenFlow(discord.user("1002"), theirChannel, day(2), day(3));

        InteractionHandle list = discord.user("1003").in(ourChannel).slash("poll").sub("list").emit();

        assertRepliedEphemerally(list, "Open polls:\n- #" + ours.getId() + " in <#91011>\n");
        assertThat(list.content()).doesNotContain(theirs.getId()).doesNotContain("91012");
    }

    @Test
    void pollCommand_whenSubcommandMissing_repliesWithExplicitError() {
        bot.start();

        // The command is registered with subcommands only, so Discord's client cannot send it bare: this is what
        // a forged interaction looks like, and the bot has to answer it anyway.
        InteractionHandle bare = discord.user("1001").in(guild.textChannel("9002")).slash("poll").emit();

        assertRepliedEphemerally(bare, "Missing subcommand");
    }

    @Test
    void pollCommand_whenSubcommandUnknown_repliesWithExplicitError() {
        bot.start();

        // Likewise a forged interaction: the registered command has no subcommand called "unexpected".
        InteractionHandle unknown = discord.user("1001").in(guild.textChannel("9003")).slash("poll").sub("unexpected").emit();

        assertRepliedEphemerally(unknown, "Unknown poll subcommand");
    }

    @Test
    void pollRepost_whenDestinationProvided_repostsPollAndDeletesOldMessage() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("93021");
        FakeChannel destination = postableBy(guild.textChannel("93022"), creator);
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));
        FakeMessage oldMessage = onlyMessageIn(source);

        InteractionHandle repost = repost(creator, source, poll.getId(), destination);

        assertAnsweredAfterDeferral(repost, "Poll reposted.");
        FakeMessage reposted = onlyMessageIn(destination);
        assertThat(reposted.content()).isEqualTo(oldMessage.content());
        assertThat(reposted.customIds()).isEqualTo(oldMessage.customIds());
        Poll linked = pollStore().findByMessageId(reposted.id()).orElseThrow();
        assertThat(linked.getId()).isEqualTo(poll.getId());
        assertThat(linked.getChannelId()).isEqualTo(destination.id());
        assertThat(linked.getMessageId()).isEqualTo(reposted.id());
        // The bot deletes the old message without waiting for it.
        Await.until("the old poll message is deleted", oldMessage::isDeleted);
        assertThat(source.messages()).isEmpty();
    }

    @Test
    void pollRepost_whenRequesterIsNotCreator_repliesWithAuthorizationError() {
        bot.start();
        FakeUser owner = discord.user("1001");
        FakeUser other = discord.user("1002");
        FakeChannel source = guild.textChannel("93301");
        FakeChannel destination = postableBy(guild.textChannel("93303"), other);
        Poll poll = createPollThroughWhenFlow(owner, source, day(2), day(3));
        FakeMessage oldMessage = onlyMessageIn(source);

        InteractionHandle repost = repost(other, source, poll.getId(), destination);

        assertRepliedEphemerally(repost, "Only the poll creator can repost.");
        assertThat(destination.messages()).isEmpty();
        assertThat(oldMessage.isDeleted()).isFalse();
        assertThat(pollStore().findByMessageId(oldMessage.id())).isPresent();
        assertThat(stored(poll).getChannelId()).isEqualTo(source.id());
    }

    @Test
    void pollRepost_withoutDestinationOption_usesCurrentChannel() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("93311");
        FakeChannel current = postableBy(guild.textChannel("93312"), creator);
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));
        FakeMessage oldMessage = onlyMessageIn(source);

        InteractionHandle repost = repost(creator, current, poll.getId(), null);

        assertAnsweredAfterDeferral(repost, "Poll reposted.");
        FakeMessage reposted = onlyMessageIn(current);
        Await.until("the old poll message is deleted", oldMessage::isDeleted);
        Poll linked = pollStore().findByMessageId(reposted.id()).orElseThrow();
        assertThat(linked.getId()).isEqualTo(poll.getId());
        assertThat(linked.getChannelId()).isEqualTo(current.id());
    }

    @Test
    void pollRepost_whenDestinationIsNotTextSendable_repliesWithValidationError() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("93321");
        FakeChannel category = guild.categoryChannel("93323");
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));
        FakeMessage oldMessage = onlyMessageIn(source);

        InteractionHandle repost = repost(creator, source, poll.getId(), category);

        assertAnsweredAfterDeferral(repost, "Destination must be a text-sendable channel.");
        assertThat(oldMessage.isDeleted()).isFalse();
        assertThat(pollStore().findByMessageId(oldMessage.id())).isPresent();
    }

    @Test
    void pollRepost_whenPollIsClosed_repostsWithoutDeletingPreviousMessage() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("93331");
        FakeChannel destination = postableBy(guild.textChannel("93332"), creator);
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));
        FakeMessage oldMessage = onlyMessageIn(source);
        clickPollButton(creator.id(), poll, InteractionIds.CLOSE_PREFIX);
        assertThat(stored(poll).isClosed()).isTrue();

        InteractionHandle repost = repost(creator, source, poll.getId(), destination);

        assertAnsweredAfterDeferral(repost, "Poll reposted.");
        FakeMessage reposted = onlyMessageIn(destination);
        assertThat(reposted.fileNames()).containsExactly(PollRender.GRID_IMAGE_FILENAME);
        assertThat(pollStore().findByMessageId(reposted.id())).isPresent();
        // Where the bot does delete the old message it does so before the handler finishes (the fake answers at once),
        // so once the handler has finished a message that is still there was not deleted.
        assertThat(oldMessage.isDeleted()).isFalse();
        assertThat(source.messages()).containsExactly(oldMessage);
    }

    @Test
    void pollRepost_whenGridAttachmentIsAvailable_includesAttachmentOnPostedMessage() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("93341");
        FakeChannel destination = postableBy(guild.textChannel("93342"), creator);
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));
        FakeMessage oldMessage = onlyMessageIn(source);
        clickPollButton(creator.id(), poll, InteractionIds.VIEW_PREFIX);
        assertThat(stored(poll).getViewMode()).isEqualTo(Poll.ViewMode.GRID);

        InteractionHandle repost = repost(creator, source, poll.getId(), destination);

        assertAnsweredAfterDeferral(repost, "Poll reposted.");
        FakeMessage reposted = onlyMessageIn(destination);
        assertThat(reposted.fileNames()).containsExactly(PollRender.GRID_IMAGE_FILENAME);
        assertThat(reposted.files().getFirst().bytes()).isNotEmpty();
        assertThat(pollStore().findByMessageId(reposted.id())).isPresent();
        Await.until("the old poll message is deleted", oldMessage::isDeleted);
    }

    @Test
    void pollRepost_whenPollBelongsToAnotherGuild_isUnknownHere() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel foreignChannel = discord.guild("99002").textChannel("93041");
        FakeChannel destination = postableBy(guild.textChannel("93042"), creator);
        FakeChannel here = guild.textChannel("93044");
        Poll foreign = createPollThroughWhenFlow(creator, foreignChannel, day(2), day(3));
        FakeMessage foreignMessage = onlyMessageIn(foreignChannel);

        InteractionHandle repost = repost(creator, here, foreign.getId(), destination);

        assertRepliedEphemerally(repost, "Unknown poll id");
        assertThat(destination.messages()).isEmpty();
        assertThat(foreignMessage.isDeleted()).isFalse();
        assertThat(stored(foreign).getMessageId()).isEqualTo(foreignMessage.id());
    }

    @Test
    void pollRepost_whenRequesterMaySendInDestination_repostsThere() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("93051");
        FakeChannel destination = guild.textChannel("93052")
                .permissions(creator.id(), PermissionSet.of(Permission.VIEW_CHANNEL, Permission.SEND_MESSAGES));
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));

        InteractionHandle repost = repost(creator, source, poll.getId(), destination);

        assertAnsweredAfterDeferral(repost, "Poll reposted.");
        FakeMessage reposted = onlyMessageIn(destination);
        assertThat(stored(poll).getChannelId()).isEqualTo(destination.id());
        assertThat(stored(poll).getMessageId()).isEqualTo(reposted.id());
    }

    /** A poll creator could make the bot post, mentions and all, in a read-only channel. */
    @Test
    void pollRepost_whenRequesterCannotSendMessagesInDestination_isRefused() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("93061");
        FakeChannel announcements = guild.textChannel("93062").permissions(creator.id(), PermissionSet.of(Permission.VIEW_CHANNEL));
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));
        FakeMessage oldMessage = onlyMessageIn(source);

        InteractionHandle repost = repost(creator, source, poll.getId(), announcements);

        assertAnsweredAfterDeferral(repost, NO_PERMISSION);
        assertThat(announcements.messages()).isEmpty();
        assertThat(oldMessage.isDeleted()).isFalse();
        assertThat(stored(poll).getMessageId()).isEqualTo(oldMessage.id());
        assertThat(stored(poll).getChannelId()).isEqualTo(source.id());
    }

    @Test
    void pollRepost_whenRequesterCannotSeeDestination_isRefused() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("93071");
        FakeChannel hidden = guild.textChannel("93072").permissions(creator.id(), PermissionSet.of(Permission.SEND_MESSAGES));
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));
        FakeMessage oldMessage = onlyMessageIn(source);

        InteractionHandle repost = repost(creator, source, poll.getId(), hidden);

        assertAnsweredAfterDeferral(repost, NO_PERMISSION);
        assertThat(hidden.messages()).isEmpty();
        assertThat(oldMessage.isDeleted()).isFalse();
        assertThat(stored(poll).getMessageId()).isEqualTo(oldMessage.id());
        assertThat(stored(poll).getChannelId()).isEqualTo(source.id());
    }

    @Test
    void pollRepost_whenDestinationBelongsToAnotherGuild_isRefused() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("93081");
        FakeChannel elsewhere = discord.guild("99002").textChannel("93082")
                .permissions(creator.id(), PermissionSet.of(Permission.VIEW_CHANNEL, Permission.SEND_MESSAGES));
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));
        FakeMessage oldMessage = onlyMessageIn(source);

        InteractionHandle repost = repost(creator, source, poll.getId(), elsewhere);

        assertAnsweredAfterDeferral(repost, NO_PERMISSION);
        assertThat(elsewhere.messages()).isEmpty();
        assertThat(oldMessage.isDeleted()).isFalse();
        assertThat(stored(poll).getMessageId()).isEqualTo(oldMessage.id());
        assertThat(stored(poll).getChannelId()).isEqualTo(source.id());
    }

    @Test
    void pollRepost_acceptsTheIdExactlyAsPollListPrintsIt() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("98122");
        FakeChannel destination = postableBy(guild.textChannel("98124"), creator);
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));

        InteractionHandle repost = repost(creator, source, "#" + poll.getId(), destination);

        assertThat(repost.content()).isEqualTo("Poll reposted.");
        assertAnsweredAfterDeferral(repost, "Poll reposted.");
        assertThat(onlyMessageIn(destination).id()).isEqualTo(stored(poll).getMessageId());
    }

    @Test
    void pollRepost_whenTheIdIsPaddedWithSpaces_stillFindsThePoll() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("98125");
        FakeChannel destination = postableBy(guild.textChannel("98126"), creator);
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));

        InteractionHandle repost = repost(creator, source, " # " + poll.getId() + " ", destination);

        assertAnsweredAfterDeferral(repost, "Poll reposted.");
    }

    @Test
    void pollRepost_whenOnlyTheHashIsGiven_isAnUnknownPoll() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("98127");
        createPollThroughWhenFlow(creator, source, day(2), day(3));

        InteractionHandle repost = repost(creator, source, "#", null);

        assertRepliedEphemerally(repost, "Unknown poll id");
    }

    @Test
    void pollCommands_inADirectMessage_sayTheyOnlyWorkInAServer() {
        bot.start();
        FakeUser creator = discord.user("1001");
        FakeChannel source = guild.textChannel("98128");
        Poll poll = createPollThroughWhenFlow(creator, source, day(2), day(3));
        FakeChannel dm = discord.dmChannel("98129");

        InteractionHandle list = creator.in(dm).slash("poll").sub("list").emit();
        InteractionHandle repost = repost(creator, dm, poll.getId(), null);

        assertRepliedEphemerally(list, "The /poll command only works in a server.");
        assertRepliedEphemerally(repost, "The /poll command only works in a server.");
        assertThat(dm.messages()).isEmpty();
        assertThat(stored(poll).getChannelId()).isEqualTo(source.id());
    }
}
