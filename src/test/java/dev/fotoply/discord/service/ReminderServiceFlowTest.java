package dev.fotoply.discord.service;

import org.mockito.ArgumentCaptor;
import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.spec.MessageCreateMono;
import discord4j.discordjson.json.MessageReferenceData;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static dev.fotoply.discord.TestDates.dates;
import static dev.fotoply.discord.TestDates.date;

class ReminderServiceFlowTest {

    @Test
    void sendReminders_whenNoOpenPolls_returnsZero() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollStore.openPolls()).thenReturn(List.of());

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());

        assertThat(service.sendReminders(false, null).block()).isZero();
    }

    @Test
    void sendReminders_whenPollProcessingThrows_countsAsZeroAndContinues() {
        Poll poll = new Poll("poll-err", "1101", "creator", dates("2026-04-19"), null, 0L);
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollStore.openPolls()).thenReturn(List.of(poll));

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC()) {
            @Override
            protected Mono<Integer> processPollReminder(Poll ignored, boolean force) {
                return Mono.error(new RuntimeException("processing failed"));
            }
        };

        assertThat(service.sendReminders(false, null).block()).isZero();
    }

    @Test
    void sendReminders_whenOnePollNeverCompletes_timesOutAndStillProcessesRemainingChannels() {
        Poll stuck = new Poll("poll-stuck", "3001", "creator", dates("2026-04-19"), null, 0L);
        Poll healthy = new Poll("poll-healthy", "3002", "creator", dates("2026-04-19"), null, 0L);
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollStore.openPolls()).thenReturn(List.of(stuck, healthy));

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC()) {
            @Override
            protected Duration perPollTimeout() {
                return Duration.ofMillis(50);
            }

            @Override
            protected Mono<Integer> processPollReminder(Poll poll, boolean force) {
                return "poll-stuck".equals(poll.getId()) ? Mono.never() : Mono.just(1);
            }
        };

        assertThat(service.sendReminders(false, null).block()).isEqualTo(1);
    }

    @Test
    void sendReminders_whenSubscribedTwice_rereadsOpenPolls() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollStore.openPolls()).thenReturn(List.of());

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());
        Mono<Integer> sweep = service.sendReminders(false, null);

        verify(pollStore, never()).openPolls();
        assertThat(sweep.block()).isZero();
        assertThat(sweep.block()).isZero();
        verify(pollStore, times(2)).openPolls();
    }

    @Test
    void sendReminders_whenChannelFilterProvided_processesOnlyMatchingPolls() {
        Poll keep = new Poll("poll-keep", "2001", "creator", dates("2026-04-19"), null, 0L);
        Poll skip = new Poll("poll-skip", "2002", "creator", dates("2026-04-19"), null, 0L);
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollStore.openPolls()).thenReturn(List.of(keep, skip));

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC()) {
            @Override
            protected Mono<Integer> processPollReminder(Poll poll, boolean force) {
                return Mono.just("poll-keep".equals(poll.getId()) ? 1 : 99);
            }
        };

        assertThat(service.sendReminders(true, "2001").block()).isEqualTo(1);
    }

    @Test
    void sendReminders_whenChannelHasSeveralOpenPolls_remindsAllOfThemInOneSweep() throws Exception {
        // Every poll keeps its own reminder time, so reminding the first poll of a channel says nothing
        // about the other polls in that channel.
        Poll newer = new Poll("poll-newer", "5001", "creator", dates("2026-04-19"), null, 0L);
        Poll older = new Poll("poll-older", "5001", "creator", dates("2026-04-20"), null, 0L);

        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);

        when(pollStore.openPolls()).thenReturn(List.of(newer, older));
        when(client.getChannelById(Snowflake.of("5001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId().asString()).thenReturn("guild-5001");

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC()) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll poll) {
                return Mono.just(Set.of("u1"));
            }

            @Override
            protected Mono<List<String>> sendMentionMessages(GuildMessageChannel target, Poll poll, Set<String> userIds) {
                return Mono.just(List.of("sent-" + poll.getId()));
            }
        };

        assertThat(service.sendReminders(false, null).block()).isEqualTo(2);
        verify(pollStore).setLastRemindedAt(ArgumentMatchers.eq("poll-newer"), ArgumentMatchers.anyLong());
        verify(pollStore).setLastRemindedAt(ArgumentMatchers.eq("poll-older"), ArgumentMatchers.anyLong());
    }

    @Test
    void nonRespondersForPoll_whenMembersLoaded_filtersBotsAndRespondersAndRoleMismatches() {
        Poll poll = new Poll("poll-1", "1001", "creator", dates("2026-04-19"), Set.of("3001"), 0L);
        poll.addVote(date("2026-04-19"), "9001");

        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        PollStore pollStore = mock(PollStore.class);

        Member user1 = mock(Member.class);
        Member user2 = mock(Member.class);
        Member bot = mock(Member.class);

        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getMembers()).thenReturn(Flux.just(user1, user2, bot));
        when(channel.getGuild()).thenReturn(Mono.empty());

        when(user1.isBot()).thenReturn(false);
        when(user1.getId()).thenReturn(Snowflake.of("9001"));
        when(user1.getRoleIds()).thenReturn(Set.of(Snowflake.of("3001")));

        when(user2.isBot()).thenReturn(false);
        when(user2.getId()).thenReturn(Snowflake.of("9002"));
        when(user2.getRoleIds()).thenReturn(Set.of(Snowflake.of("3002")));

        when(bot.isBot()).thenReturn(true);

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());

        assertThat(service.nonRespondersForPoll(poll).block()).isEmpty();
    }

    @Test
    void responseStatusForPoll_whenThreeEligibleAndOnlyTwoResponded_isNotFullyResponded() {
        Poll poll = new Poll("poll-1b", "1001", "creator", dates("2026-04-19"), null, 0L);
        poll.addVote(date("2026-04-19"), "9001");
        poll.addVote(date("2026-04-19"), "9002");

        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        PollStore pollStore = mock(PollStore.class);

        Member user1 = mock(Member.class);
        Member user2 = mock(Member.class);
        Member user3 = mock(Member.class);

        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getMembers()).thenReturn(Flux.just(user1, user2, user3));
        when(channel.getGuild()).thenReturn(Mono.empty());

        when(user1.isBot()).thenReturn(false);
        when(user1.getId()).thenReturn(Snowflake.of("9001"));

        when(user2.isBot()).thenReturn(false);
        when(user2.getId()).thenReturn(Snowflake.of("9002"));

        when(user3.isBot()).thenReturn(false);
        when(user3.getId()).thenReturn(Snowflake.of("9003"));

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());
        ReminderService.PollResponseStatus status = service.responseStatusForPoll(poll).block();

        assertThat(status).isNotNull();
        assertThat(status.eligibleIds()).containsExactlyInAnyOrder("9001", "9002", "9003");
        assertThat(status.responderIds()).containsExactlyInAnyOrder("9001", "9002");
        assertThat(status.nonResponderIds()).containsExactly("9003");
        assertThat(status.everyoneEligibleResponded()).isFalse();
    }

    @Test
    void responseStatusForPoll_whenRoleScopedThreeEligibleAndOnlyTwoResponded_isNotFullyResponded() {
        Poll poll = new Poll("poll-1c", "1001", "creator", dates("2026-04-19"), Set.of("3001"), 0L);
        poll.addVote(date("2026-04-19"), "9001");
        poll.addVote(date("2026-04-19"), "9002");

        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        PollStore pollStore = mock(PollStore.class);

        Member user1 = mock(Member.class);
        Member user2 = mock(Member.class);
        Member user3 = mock(Member.class);

        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getMembers()).thenReturn(Flux.just(user1, user2, user3));
        when(channel.getGuild()).thenReturn(Mono.empty());

        when(user1.isBot()).thenReturn(false);
        when(user1.getId()).thenReturn(Snowflake.of("9001"));
        when(user1.getRoleIds()).thenReturn(Set.of(Snowflake.of("3001")));

        when(user2.isBot()).thenReturn(false);
        when(user2.getId()).thenReturn(Snowflake.of("9002"));
        when(user2.getRoleIds()).thenReturn(Set.of(Snowflake.of("3001")));

        when(user3.isBot()).thenReturn(false);
        when(user3.getId()).thenReturn(Snowflake.of("9003"));
        when(user3.getRoleIds()).thenReturn(Set.of(Snowflake.of("3001")));

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());
        ReminderService.PollResponseStatus status = service.responseStatusForPoll(poll).block();

        assertThat(status).isNotNull();
        assertThat(status.eligibleIds()).containsExactlyInAnyOrder("9001", "9002", "9003");
        assertThat(status.responderIds()).containsExactlyInAnyOrder("9001", "9002");
        assertThat(status.nonResponderIds()).containsExactly("9003");
        assertThat(status.everyoneEligibleResponded()).isFalse();
    }

    @Test
    void responseStatusForPoll_whenUnscopedAndEveryChannelMemberVoted_isFullyResponded() {
        Poll poll = new Poll("poll-1d0", "1001", "creator", dates("2026-04-19"), null, 0L);
        poll.addVote(date("2026-04-19"), "9001");
        poll.addVote(date("2026-04-19"), "9002");
        poll.addVote(date("2026-04-19"), "9003");
        poll.addVote(date("2026-04-19"), "9004");
        poll.addVote(date("2026-04-19"), "9005");

        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        PollStore pollStore = mock(PollStore.class);

        Member user1 = mock(Member.class);
        Member user2 = mock(Member.class);
        Member user3 = mock(Member.class);
        Member user4 = mock(Member.class);
        Member user5 = mock(Member.class);

        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getMembers()).thenReturn(Flux.just(user1, user2, user3, user4, user5));

        when(user1.isBot()).thenReturn(false);
        when(user1.getId()).thenReturn(Snowflake.of("9001"));
        when(user2.isBot()).thenReturn(false);
        when(user2.getId()).thenReturn(Snowflake.of("9002"));
        when(user3.isBot()).thenReturn(false);
        when(user3.getId()).thenReturn(Snowflake.of("9003"));
        when(user4.isBot()).thenReturn(false);
        when(user4.getId()).thenReturn(Snowflake.of("9004"));
        when(user5.isBot()).thenReturn(false);
        when(user5.getId()).thenReturn(Snowflake.of("9005"));

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());
        ReminderService.PollResponseStatus status = service.responseStatusForPoll(poll).block();

        assertThat(status).isNotNull();
        assertThat(status.eligibleIds()).containsExactlyInAnyOrder("9001", "9002", "9003", "9004", "9005");
        assertThat(status.nonResponderIds()).isEmpty();
        assertThat(status.everyoneEligibleResponded()).isTrue();
    }

    @Test
    void responseStatusForPoll_whenRoleScoped_channelMembersOnlyAndRoleFiltered() {
        Poll poll = new Poll("poll-1d", "1001", "creator", dates("2026-04-19"), Set.of("3001"), 0L);
        poll.addVote(date("2026-04-19"), "9001");
        poll.addVote(date("2026-04-19"), "9002");

        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        PollStore pollStore = mock(PollStore.class);

        Member user1 = mock(Member.class);
        Member user2 = mock(Member.class);
        Member user3 = mock(Member.class);

        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getMembers()).thenReturn(Flux.just(user1, user2, user3));

        when(user1.isBot()).thenReturn(false);
        when(user1.getId()).thenReturn(Snowflake.of("9001"));
        when(user1.getRoleIds()).thenReturn(Set.of(Snowflake.of("3001")));

        when(user2.isBot()).thenReturn(false);
        when(user2.getId()).thenReturn(Snowflake.of("9002"));
        when(user2.getRoleIds()).thenReturn(Set.of(Snowflake.of("3001")));

        when(user3.isBot()).thenReturn(false);
        when(user3.getId()).thenReturn(Snowflake.of("9003"));
        when(user3.getRoleIds()).thenReturn(Set.of(Snowflake.of("3002")));

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());
        ReminderService.PollResponseStatus status = service.responseStatusForPoll(poll).block();

        assertThat(status).isNotNull();
        assertThat(status.eligibleIds()).containsExactlyInAnyOrder("9001", "9002");
        assertThat(status.nonResponderIds()).isEmpty();
        assertThat(status.everyoneEligibleResponded()).isTrue();
    }

    @Test
    void sendReminders_force_whenNonRespondersEmpty_deletesTrackedReminderAndReturnsZero() throws Exception {
        Poll poll = new Poll("poll-2", "1002", "creator", dates("2026-04-19"), null, 0L);
        poll.setReminderMessageIds(List.of("7001"));

        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);
        Message existing = mock(Message.class);

        when(pollStore.openPolls()).thenReturn(List.of(poll));
        when(client.getChannelById(Snowflake.of("1002")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId().asString()).thenReturn("guild-2");
        when(channel.getMessageById(Snowflake.of("7001"))).thenReturn(Mono.just(existing));
        when(existing.delete()).thenReturn(Mono.empty());

        when(pollStore.getChannelConfig("1002", ChannelConfigKeys.REMINDERS_ENABLED)).thenReturn(Optional.of("true"));
        when(pollStore.getChannelConfig("1002", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).thenReturn(Optional.of("24"));
        when(pollStore.getChannelConfig("1002", ChannelConfigKeys.REMINDERS_START_TIME)).thenReturn(Optional.empty());

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC()) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll ignored) {
                return Mono.just(Set.of());
            }
        };

        assertThat(service.sendReminders(true, null).block()).isZero();
        verify(pollStore).setReminderMessageIds("poll-2", List.of());
    }

    @Test
    void sendReminders_force_whenNonRespondersExistAndChannelMissing_returnsZero() {
        Poll poll = new Poll("poll-3", "1003", "creator", dates("2026-04-19"), null, 0L);

        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);
        when(pollStore.openPolls()).thenReturn(List.of(poll));
        when(client.getChannelById(Snowflake.of("1003")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.empty());
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId().asString()).thenReturn("guild-3");
        when(pollStore.getChannelConfig("1003", ChannelConfigKeys.REMINDERS_ENABLED)).thenReturn(Optional.of("true"));
        when(pollStore.getChannelConfig("1003", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).thenReturn(Optional.of("24"));
        when(pollStore.getChannelConfig("1003", ChannelConfigKeys.REMINDERS_START_TIME)).thenReturn(Optional.empty());

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC()) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll ignored) {
                return Mono.just(new LinkedHashSet<>(Set.of("u1", "u2")));
            }
        };

        assertThat(service.sendReminders(true, null).block()).isZero();
    }

    /** A poll with no role restriction reminds everyone in the channel. */
    @Test
    void memberMatchesRoles_whenNoTargetRoles_matchesEveryMember() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());
        Member member = mock(Member.class);

        assertThat(service.memberMatchesRoles(member, null)).isTrue();
        assertThat(service.memberMatchesRoles(member, Set.of())).isTrue();
        verify(member, never()).getRoleIds();
    }

    @Test
    void deleteTrackedReminder_whenNothingIsTracked_isANoOpOnBothOverloads() {
        Poll poll = new Poll("poll-blank-reminder", "1501", "creator", dates("2026-04-19"), null, 0L);

        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        PollStore pollStore = mock(PollStore.class);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());

        assertThat(service.deleteTrackedReminder(poll).block()).isNull();
        assertThat(service.deleteTrackedReminder(channel, poll).block()).isNull();

        verify(client, never()).getChannelById(ArgumentMatchers.any(Snowflake.class));
        verify(channel, never()).getMessageById(ArgumentMatchers.any(Snowflake.class));
    }

    /**
     * A poll whose message id is present but empty cannot be replied to, so the reminder has to go
     * out as a plain channel message rather than a reply against a bogus snowflake.
     */
    @Test
    void sendMentionMessages_whenPollMessageIdIsBlank_sendsWithoutAReplyReference() {
        Poll poll = new Poll("poll-blank-message", "1601", "creator", dates("2026-04-19"), null, 0L);
        poll.setMessageId("   ");

        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        Message sent = mock(Message.class);
        when(sent.getId()).thenReturn(Snowflake.of("7007"));
        when(channel.createMessage(ArgumentMatchers.anyString())).thenReturn(createMono);
        stubEmitting(createMono, sent);

        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());

        assertThat(service.sendMentionMessages(channel, poll, Set.of("u1")).block()).containsExactly("7007");
        verify(createMono, never()).withMessageReference(ArgumentMatchers.any(MessageReferenceData.class));
    }

    /**
     * When every mention chunk fails to send there is no message id to track, and the reminder must
     * not overwrite the tracked id with an empty one.
     */
    @Test
    void processPollReminder_whenNoReminderMessageWasSent_leavesTheTrackedIdAlone() throws Exception {
        Poll poll = new Poll("poll-no-id", "1701", "creator", dates("2026-04-19"), null, 0L);

        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);

        when(client.getChannelById(Snowflake.of("1701")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId().asString()).thenReturn("guild-1701");

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC()) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll ignored) {
                return Mono.just(Set.of("u1"));
            }

            @Override
            protected Mono<List<String>> sendMentionMessages(GuildMessageChannel target, Poll ignored, Set<String> userIds) {
                return Mono.empty();
            }
        };

        assertThat(service.processPollReminder(poll, true).block()).isEqualTo(1);
        verify(pollStore, never()).setReminderMessageIds(ArgumentMatchers.anyString(), ArgumentMatchers.anyList());
        verify(pollStore).setLastRemindedAt(ArgumentMatchers.eq("poll-no-id"), ArgumentMatchers.anyLong());
    }

    @SuppressWarnings("unchecked")
    private static void stubEmitting(MessageCreateMono createMono, Message sent) {
        Mockito.doAnswer(invocation -> {
            CoreSubscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onNext(sent);
            subscriber.onComplete();
            return null;
        }).when(createMono).subscribe((CoreSubscriber<? super Message>) ArgumentMatchers.any());
        Mockito.doAnswer(invocation -> {
            Subscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onNext(sent);
            subscriber.onComplete();
            return null;
        }).when(createMono).subscribe((Subscriber<? super Message>) ArgumentMatchers.any());
    }

    @Test
    void splitMentions_whenMaxLengthSmall_splitsIntoMultipleChunks() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());

        List<String> chunks = service.splitMentions(new LinkedHashSet<>(Set.of("1", "22", "333")), 6);

        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks).allMatch(chunk -> chunk.length() <= 6);
    }

    /**
     * "<@1> <@2>" is exactly 9 characters, so 9 is the last budget that still fits both mentions in one
     * message. The separating space has to be part of the budget arithmetic for that to hold.
     */
    @Test
    void splitMentions_whenChunkFitsExactly_keepsMentionsTogetherInOneChunk() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());

        List<String> chunks = service.splitMentions(orderedIds("1", "2"), 9);

        assertThat(chunks).containsExactly("<@1> <@2>");
    }

    @Test
    void splitMentions_whenChunkIsOneCharacterTooSmall_splitsBeforeTheOverflowingMention() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());

        List<String> chunks = service.splitMentions(orderedIds("1", "2"), 8);

        assertThat(chunks).containsExactly("<@1>", "<@2>");
    }

    @Test
    void splitMentions_whenSingleMentionExceedsBudget_stillEmitsItRatherThanDroppingTheUser() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());

        assertThat(service.splitMentions(orderedIds("1"), 1)).containsExactly("<@1>");
    }

    @Test
    void splitMentions_whenNoUsers_returnsNoChunks() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());

        assertThat(service.splitMentions(orderedIds(), 100)).isEmpty();
    }

    /**
     * The mention budget has to leave room for the prefix that gets prepended to every chunk, otherwise
     * a full chunk plus prefix would overflow Discord's 2000 character message limit.
     */
    @Test
    void sendMentionMessages_whenSplitting_budgetsMentionsAgainstTheRemainingMessageLimit() {
        Poll poll = new Poll("poll-budget", "1401", "creator", dates("2026-04-19"), null, 0L);
        poll.setMessageId("9001");
        GuildMessageChannel channel = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
        AtomicInteger observedMaxLen = new AtomicInteger();

        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC()) {
            @Override
            protected List<String> splitMentions(Set<String> users, int maxLen) {
                observedMaxLen.set(maxLen);
                return List.of();
            }
        };

        assertThat(service.sendMentionMessages(channel, poll, Set.of("u1")).block()).isNull();

        String prefix = "Reminder: please respond to the poll above\n";
        assertThat(observedMaxLen.get()).isEqualTo(2000 - prefix.length());
    }

    private static LinkedHashSet<String> orderedIds(String... ids) {
        return new LinkedHashSet<>(List.of(ids));
    }

    @Test
    void memberMatchesRoles_whenTargetsEmpty_allowsMember() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());
        Member member = mock(Member.class);

        assertThat(service.memberMatchesRoles(member, Set.of())).isTrue();
    }

    @Test
    void memberMatchesRoles_whenNoOverlap_rejectsMember() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());
        Member member = mock(Member.class);
        when(member.getRoleIds()).thenReturn(Set.of(Snowflake.of("5001")));

        assertThat(service.memberMatchesRoles(member, Set.of("5002"))).isFalse();
    }

    @Test
    void currentSlot_whenNowBeforeAnchor_rollsBackToPriorSlot() {
        Instant now = Instant.parse("2026-04-17T00:30:00Z");
        Long slot = ReminderService.currentSlot(6, "06:00", now);
        assertThat(slot).isNotNull();
        // "Before the anchor" means stepping back to the previous 6h slot, which is midnight - not
        // merely to some earlier instant, which is all this used to check.
        assertThat(Instant.ofEpochMilli(slot)).isEqualTo(Instant.parse("2026-04-17T00:00:00Z"));
    }

    @Test
    void currentSlot_whenStartTimeInvalid_returnsNull() {
        assertThat(ReminderService.currentSlot(6, "bad-time", Instant.parse("2026-04-17T01:00:00Z"))).isNull();
    }

    @Test
    void processPollReminder_whenRemindersDisabledForChannel_returnsZeroWithoutFurtherWork() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        Poll poll = new Poll("poll-11", "1011", "creator", dates("2026-04-19"), null, 0L);

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ChannelSettings.Reminders(false, 24, null),
                Set.of("u1"),
                "id-1"
        );

        assertThat(service.processPollReminder(poll, false).block()).isZero();
        assertThat(service.deleteCalled.get()).isFalse();
    }

    @Test
    void processPollReminder_whenNoNonResponders_deletesTrackedAndReturnsZero() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        Poll poll = new Poll("poll-12", "1012", "creator", dates("2026-04-19"), null, 0L);

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ChannelSettings.Reminders(true, 24, null),
                Set.of(),
                ""
        );

        assertThat(service.processPollReminder(poll, false).block()).isZero();
        assertThat(service.deleteCalled.get()).isTrue();
    }

    @Test
    void processPollReminder_whenChannelMissing_returnsZero() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        Poll poll = new Poll("poll-13", "1013", "creator", dates("2026-04-19"), null, 0L);
        when(client.getChannelById(Snowflake.of("1013")).ofType(GuildMessageChannel.class)).thenReturn(Mono.empty());

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ChannelSettings.Reminders(true, 24, null),
                Set.of("u1"),
                "sent-1"
        );

        assertThat(service.processPollReminder(poll, false).block()).isZero();
    }

    @Test
    void processPollReminder_whenReminderSent_persistsMessageIdAndReminderTimeOnThePoll() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Poll poll = new Poll("poll-14", "1014", "creator", dates("2026-04-19"), null, 0L);
        when(client.getChannelById(Snowflake.of("1014")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ChannelSettings.Reminders(true, 12, "06:00"),
                Set.of("u1", "u2"),
                "sent-14"
        );

        long before = System.currentTimeMillis();
        assertThat(service.processPollReminder(poll, true).block()).isEqualTo(1);
        verify(pollStore).setReminderMessageIds("poll-14", List.of("sent-14"));
        ArgumentCaptor<Long> remindedAt = ArgumentCaptor.forClass(Long.class);
        verify(pollStore).setLastRemindedAt(ArgumentMatchers.eq("poll-14"), remindedAt.capture());
        assertThat(remindedAt.getValue()).isBetween(before, System.currentTimeMillis());
        // Reminder timing is the poll's own business now; nothing about it belongs in channel config.
        verify(pollStore, never()).setChannelConfig(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
    }

    @Test
    void processPollReminder_whenReminderMessagePersistenceFails_continuesAndReturnsOne() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Poll poll = new Poll("poll-15", "1015", "creator", dates("2026-04-19"), null, 0L);
        when(client.getChannelById(Snowflake.of("1015")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        Mockito.doThrow(new RuntimeException("persist failed"))
                .when(pollStore).setReminderMessageIds("poll-15", List.of("sent-15"));

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ChannelSettings.Reminders(true, 24, null),
                Set.of("u1"),
                "sent-15"
        );

        assertThat(service.processPollReminder(poll, true).block()).isEqualTo(1);
        // The reminder time is written first, so losing the message id cannot cause a second ping.
        verify(pollStore).setLastRemindedAt(ArgumentMatchers.eq("poll-15"), ArgumentMatchers.anyLong());
    }

    @Test
    void processPollReminder_whenReminderAlreadyTracked_usesResolvedChannelToDeleteItBeforeSending() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Message previousReminder = mock(Message.class);
        Poll poll = new Poll("poll-16", "1016", "creator", dates("2026-04-19"), null, 0L);
        poll.setReminderMessageIds(List.of("900016"));
        MessageCreateMono createMono = completedMessageCreateMono("900017");

        when(client.getChannelById(Snowflake.of("1016")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.just(channel))
                .thenReturn(Mono.empty());
        when(channel.getMessageById(Snowflake.of("900016"))).thenReturn(Mono.just(previousReminder));
        when(previousReminder.delete()).thenReturn(Mono.empty());
        when(channel.getId()).thenReturn(Snowflake.of("1016"));
        when(channel.createMessage(ArgumentMatchers.contains("Reminder: please respond to the poll")))
                .thenReturn(createMono);

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC()) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll ignored) {
                return Mono.just(Set.of("u1"));
            }
        };

        assertThat(service.processPollReminder(poll, true).block()).isEqualTo(1);
        verify(previousReminder).delete();
        verify(pollStore).setReminderMessageIds("poll-16", List.of("900017"));
    }

    @Test
    void deleteTrackedReminder_whenDeleteFails_stillClearsTrackedId() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Message message = mock(Message.class);
        Poll poll = new Poll("poll-del", "1201", "creator", dates("2026-04-19"), null, 0L);
        poll.setReminderMessageIds(List.of("1202"));

        when(client.getChannelById(Snowflake.of("1201")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getMessageById(Snowflake.of("1202"))).thenReturn(Mono.just(message));
        when(message.delete()).thenReturn(Mono.error(new RuntimeException("discord denied")));

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());
        service.deleteTrackedReminder(poll).block();

        verify(pollStore).setReminderMessageIds("poll-del", List.of());
    }

    @Test
    void deleteTrackedReminder_whenNoReminderMessageId_returnsWithoutChannelLookup() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        Poll poll = new Poll("poll-del-empty", "1203", "creator", dates("2026-04-19"), null, 0L);

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());
        service.deleteTrackedReminder(poll).block();

        verify(client, never()).getChannelById(Snowflake.of("1203"));
        verify(pollStore, never()).setReminderMessageIds("poll-del-empty", List.of());
    }

    @Test
    void deleteTrackedReminder_whenPersistClearFails_isNonFatal() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Message message = mock(Message.class);
        Poll poll = new Poll("poll-del2", "1211", "creator", dates("2026-04-19"), null, 0L);
        poll.setReminderMessageIds(List.of("1212"));

        when(client.getChannelById(Snowflake.of("1211")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getMessageById(Snowflake.of("1212"))).thenReturn(Mono.just(message));
        when(message.delete()).thenReturn(Mono.empty());
        Mockito.doThrow(new RuntimeException("db failed"))
                .when(pollStore)
                .setReminderMessageIds("poll-del2", List.of());

        ReminderService service = new ReminderService(client, pollStore, new ConfigService(pollStore), Clock.systemUTC());
        service.deleteTrackedReminder(poll).block();

        verify(pollStore).setReminderMessageIds("poll-del2", List.of());
    }

    @Test
    void sendMentionMessages_whenUsersEmpty_returnsEmptyMono() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Poll poll = new Poll("poll-empty", "1301", "creator", dates("2026-04-19"), null, 0L);

        assertThat(service.sendMentionMessages(channel, poll, Set.of()).block()).isNull();
    }

    @Test
    void sendMentionMessages_whenMessageReferenceInvalid_fallsBackToChannelMessages() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono("1302");
        Poll poll = new Poll("poll-invalid-ref", "1301", "creator", dates("2026-04-19"), null, 0L);
        poll.setMessageId("not-a-snowflake");

        when(channel.createMessage(ArgumentMatchers.contains("Reminder: please respond to the poll above")))
                .thenReturn(createMono);

        List<String> ids = service.sendMentionMessages(channel, poll, Set.of("u1", "u2")).block();

        assertThat(ids).containsExactly("1302");
    }

    @Test
    void sendMentionMessages_whenValidPollMessageId_repliesToPollMessage() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono("1303");
        Poll poll = new Poll("poll-reply-ref", "1301", "creator", dates("2026-04-19"), null, 0L);
        poll.setMessageId("1304");
        when(channel.getId()).thenReturn(Snowflake.of("1301"));
        when(channel.createMessage(ArgumentMatchers.contains("Reminder: please respond to the poll above")))
                .thenReturn(createMono);

        List<String> ids = service.sendMentionMessages(channel, poll, Set.of("u1")).block();

        assertThat(ids).containsExactly("1303");
        verify(createMono).withMessageReference(ArgumentMatchers.any(MessageReferenceData.class));
    }

    @Test
    void sendMentionMessages_whenReplyWithMessageReferenceFails_fallsBackToNonReplyMessages() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC());
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono failingReplyMono = failedMessageCreateMono(new RuntimeException("cannot reply"));
        MessageCreateMono fallbackMono = completedMessageCreateMono("1305");
        Poll poll = new Poll("poll-reply-fail", "1301", "creator", dates("2026-04-19"), null, 0L);
        poll.setMessageId("1306");
        when(channel.getId()).thenReturn(Snowflake.of("1301"));
        when(channel.createMessage(ArgumentMatchers.contains("Reminder: please respond to the poll above")))
                .thenReturn(failingReplyMono)
                .thenReturn(fallbackMono);

        List<String> ids = service.sendMentionMessages(channel, poll, Set.of("u1")).block();

        assertThat(ids).containsExactly("1305");
        verify(failingReplyMono).withMessageReference(ArgumentMatchers.any(MessageReferenceData.class));
    }

    @Test
    void sendMentionMessages_whenMentionsSpanSeveralChunks_sendsEveryChunkExactlyOnce() {
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Poll poll = new Poll("poll-chunk-retry", "1301", "creator", dates("2026-04-19"), null, 0L);
        poll.setMessageId("1307");
        String prefix = "Reminder: please respond to the poll above\n";

        MessageCreateMono firstChunk = completedMessageCreateMono("2001");
        MessageCreateMono failingSecondChunk = failedMessageCreateMono(new RuntimeException("rate limited"));
        MessageCreateMono retriedSecondChunk = completedMessageCreateMono("2002");
        when(channel.getId()).thenReturn(Snowflake.of("1301"));
        when(channel.createMessage(prefix + "chunk-a")).thenReturn(firstChunk);
        when(channel.createMessage(prefix + "chunk-b"))
                .thenReturn(failingSecondChunk)
                .thenReturn(retriedSecondChunk);

        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC()) {
            @Override
            protected List<String> splitMentions(Set<String> users, int maxLen) {
                return List.of("chunk-a", "chunk-b");
            }
        };

        assertThat(service.sendMentionMessages(channel, poll, Set.of("u1", "u2")).block()).containsExactly("2001", "2002");
        // The second chunk carries the users who did not fit in the first message; skipping it, or
        // resending the first chunk while retrying it, are both visible to everyone in the channel.
        verify(channel, times(1)).createMessage(prefix + "chunk-a");
        verify(channel, times(2)).createMessage(prefix + "chunk-b");
    }

    /** A scheduled sweep leaves a poll alone for its first few minutes; a forced reminder does not. */
    @Test
    void processPollReminder_whenPollWasJustCreated_onlyRemindsWhenForced() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Poll poll = new Poll("poll-new", "1017", "creator", dates("2026-04-19"), null, System.currentTimeMillis());
        when(client.getChannelById(Snowflake.of("1017")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ChannelSettings.Reminders(true, 24, null),
                Set.of("u1"),
                "sent-17"
        );

        assertThat(service.processPollReminder(poll, false).block()).isZero();
        assertThat(service.processPollReminder(poll, true).block()).isEqualTo(1);
    }

    @Test
    void processPollReminder_whenPollWasRemindedWithinTheInterval_isNotDueAgain() {
        PollStore pollStore = mock(PollStore.class);
        Poll poll = new Poll("poll-recent", "1018", "creator", dates("2026-04-19"), null, 0L);
        poll.setLastRemindedAt(System.currentTimeMillis() - 3_600_000L);

        ProbeReminderService service = new ProbeReminderService(mock(GatewayDiscordClient.class), pollStore,
                new ChannelSettings.Reminders(true, 24, null),
                Set.of("u1"),
                "sent-18"
        );

        assertThat(service.processPollReminder(poll, false).block()).isZero();
    }

    @Test
    void nonRespondersForDisplay_whenMemberLookupFails_yieldsNobodyInsteadOfAnError() {
        Poll poll = new Poll("poll-display-error", "1019", "creator", dates("2026-04-19"), null, 0L);
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC()) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll ignored) {
                return Mono.error(new RuntimeException("member chunk timed out"));
            }
        };

        assertThat(service.nonRespondersForDisplay(poll).block()).isEmpty();
    }

    @Test
    void nonRespondersForDisplay_whenLookupYieldsNothing_yieldsNobody() {
        Poll poll = new Poll("poll-display-empty", "1020", "creator", dates("2026-04-19"), null, 0L);
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC()) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll ignored) {
                return Mono.empty();
            }
        };

        assertThat(service.nonRespondersForDisplay(poll).block()).isEmpty();
    }

    @Test
    void nonRespondersForDisplay_whenLookupSucceeds_passesTheNonRespondersThrough() {
        Poll poll = new Poll("poll-display-ok", "1021", "creator", dates("2026-04-19"), null, 0L);
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class), mock(ConfigService.class), Clock.systemUTC()) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll ignored) {
                return Mono.just(Set.of("u1", "u2"));
            }
        };

        assertThat(service.nonRespondersForDisplay(poll).block()).containsExactlyInAnyOrder("u1", "u2");
    }

    @SuppressWarnings("unchecked")
    private static MessageCreateMono completedMessageCreateMono(String messageId) {
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        Message sent = mock(Message.class, RETURNS_DEEP_STUBS);
        when(sent.getId()).thenReturn(Snowflake.of(messageId));
        when(createMono.withMessageReference(ArgumentMatchers.any(MessageReferenceData.class))).thenReturn(createMono);
        Mockito.doAnswer(invocation -> {
            CoreSubscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onNext(sent);
            subscriber.onComplete();
            return null;
        }).when(createMono).subscribe((CoreSubscriber<? super Message>) ArgumentMatchers.any());
        Mockito.doAnswer(invocation -> {
            Subscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onNext(sent);
            subscriber.onComplete();
            return null;
        }).when(createMono).subscribe((Subscriber<? super Message>) ArgumentMatchers.any());
        when(createMono.flatMap(ArgumentMatchers.any())).thenAnswer(invocation -> {
            Function<Message, Publisher<?>> mapper = invocation.getArgument(0);
            return Mono.from(mapper.apply(sent));
        });
        return createMono;
    }

    @SuppressWarnings("unchecked")
    private static MessageCreateMono failedMessageCreateMono(RuntimeException error) {
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        when(createMono.withMessageReference(ArgumentMatchers.any(MessageReferenceData.class))).thenReturn(createMono);
        Mockito.doAnswer(invocation -> {
            CoreSubscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onError(error);
            return null;
        }).when(createMono).subscribe((CoreSubscriber<? super Message>) ArgumentMatchers.any());
        Mockito.doAnswer(invocation -> {
            Subscriber<? super Message> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(Operators.emptySubscription());
            subscriber.onError(error);
            return null;
        }).when(createMono).subscribe((Subscriber<? super Message>) ArgumentMatchers.any());
        when(createMono.flatMap(ArgumentMatchers.any())).thenReturn(Mono.error(error));
        return createMono;
    }

    private static class ProbeReminderService extends ReminderService {
        private final Set<String> nonResponders;
        private final String mentionResult;
        private final AtomicBoolean deleteCalled = new AtomicBoolean(false);

        ProbeReminderService(GatewayDiscordClient client,
                             PollStore pollStore,
                             ChannelSettings.Reminders reminders,
                             Set<String> nonResponders,
                             String mentionResult) {
            super(client, pollStore, reminderSettings(reminders), Clock.systemUTC());
            this.nonResponders = nonResponders;
            this.mentionResult = mentionResult;
        }

        @Override
        public Mono<Set<String>> nonRespondersForPoll(Poll poll) {
            return Mono.just(nonResponders);
        }

        @Override
        public Mono<Void> deleteTrackedReminder(Poll poll) {
            deleteCalled.set(true);
            return Mono.empty();
        }

        @Override
        protected Mono<List<String>> sendMentionMessages(GuildMessageChannel channel, Poll poll, Set<String> userIds) {
            return Mono.just(List.of(mentionResult));
        }
    }

    /** Channel settings whose reminder part is fixed by the test instead of read from the store. */
    private static ConfigService reminderSettings(ChannelSettings.Reminders reminders) {
        return new ConfigService(null) {
            @Override
            public ChannelSettings settings(String channelId) {
                return new ChannelSettings(Optional.empty(), reminders,
                        new ChannelSettings.Ready(true, ChannelSettings.Ready.DEFAULT_DELAY_MS), false);
            }
        };
    }
}





