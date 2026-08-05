package dev.fotoply.discord.service;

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

class ReminderServiceFlowTest {

    @Test
    void sendReminders_whenNoOpenPolls_returnsZero() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollStore.openPolls()).thenReturn(List.of());

        ReminderService service = new ReminderService(client, pollStore);

        assertThat(service.sendReminders(false, null).block()).isZero();
    }

    @Test
    void sendReminders_whenPollProcessingThrows_countsAsZeroAndContinues() {
        Poll poll = new Poll("poll-err", "1101", "creator", List.of("2026-04-19"), null, 0L);
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollStore.openPolls()).thenReturn(List.of(poll));

        ReminderService service = new ReminderService(client, pollStore) {
            @Override
            protected Mono<Integer> processPollReminder(Poll ignored, boolean force, Mono<ReminderConfig> config) {
                return Mono.error(new RuntimeException("processing failed"));
            }
        };

        assertThat(service.sendReminders(false, null).block()).isZero();
    }

    @Test
    void sendReminders_whenOnePollNeverCompletes_timesOutAndStillProcessesRemainingChannels() {
        Poll stuck = new Poll("poll-stuck", "3001", "creator", List.of("2026-04-19"), null, 0L);
        Poll healthy = new Poll("poll-healthy", "3002", "creator", List.of("2026-04-19"), null, 0L);
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollStore.openPolls()).thenReturn(List.of(stuck, healthy));

        ReminderService service = new ReminderService(client, pollStore) {
            @Override
            protected Duration perPollTimeout() {
                return Duration.ofMillis(50);
            }

            @Override
            protected Mono<Integer> processPollReminder(Poll poll, boolean force, Mono<ReminderConfig> config) {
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

        ReminderService service = new ReminderService(client, pollStore);
        Mono<Integer> sweep = service.sendReminders(false, null);

        verify(pollStore, never()).openPolls();
        assertThat(sweep.block()).isZero();
        assertThat(sweep.block()).isZero();
        verify(pollStore, times(2)).openPolls();
    }

    @Test
    void sendReminders_whenChannelFilterProvided_processesOnlyMatchingPolls() {
        Poll keep = new Poll("poll-keep", "2001", "creator", List.of("2026-04-19"), null, 0L);
        Poll skip = new Poll("poll-skip", "2002", "creator", List.of("2026-04-19"), null, 0L);
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        when(pollStore.openPolls()).thenReturn(List.of(keep, skip));

        ReminderService service = new ReminderService(client, pollStore) {
            @Override
            protected Mono<Integer> processPollReminder(Poll poll, boolean force, Mono<ReminderConfig> config) {
                return Mono.just("poll-keep".equals(poll.getId()) ? 1 : 99);
            }
        };

        assertThat(service.sendReminders(true, "2001").block()).isEqualTo(1);
    }

    @Test
    void sendReminders_whenChannelHasSeveralOpenPolls_remindsAllOfThemInOneSweep() {
        // The reminder throttle (last-sent / last-slot) lives on the channel, but polls are processed
        // one at a time. Persisting the throttle for the first poll must not make the sweep consider
        // the remaining polls in that same channel already reminded.
        Poll newer = new Poll("poll-newer", "5001", "creator", List.of("2026-04-19"), null, 0L);
        Poll older = new Poll("poll-older", "5001", "creator", List.of("2026-04-20"), null, 0L);

        PollStore pollStore = inMemoryConfigPollStore();
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);

        when(pollStore.openPolls()).thenReturn(List.of(newer, older));
        when(client.getChannelById(Snowflake.of("5001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId().asString()).thenReturn("guild-5001");

        ReminderService service = new ReminderService(client, pollStore) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll poll) {
                return Mono.just(Set.of("u1"));
            }

            @Override
            protected Mono<String> sendMentionMessages(GuildMessageChannel target, Poll poll, Set<String> userIds) {
                return Mono.just("sent-" + poll.getId());
            }
        };

        assertThat(service.sendReminders(false, null).block()).isEqualTo(2);
    }

    /**
     * A PollStore stub whose channel_config reads reflect writes, so throttle bookkeeping behaves the
     * way it does against a real database within a single sweep.
     */
    private static PollStore inMemoryConfigPollStore() {
        PollStore pollStore = mock(PollStore.class);
        Map<String, String> config = new ConcurrentHashMap<>();
        when(pollStore.getChannelConfig(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
                .thenAnswer(invocation -> Optional.ofNullable(config.get(
                        invocation.getArgument(0) + "|" + invocation.getArgument(1) + "|" + invocation.getArgument(2))));
        Mockito.doAnswer(invocation -> config.put(
                        invocation.getArgument(0) + "|" + invocation.getArgument(1) + "|" + invocation.getArgument(2),
                        invocation.getArgument(3)))
                .when(pollStore).setChannelConfig(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                        ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
        return pollStore;
    }

    @Test
    void nonRespondersForPoll_whenMembersLoaded_filtersBotsAndRespondersAndRoleMismatches() {
        Poll poll = new Poll("poll-1", "1001", "creator", List.of("2026-04-19"), Set.of("3001"), 0L);
        poll.getSelections().get("2026-04-19").add("9001");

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

        ReminderService service = new ReminderService(client, pollStore);

        assertThat(service.nonRespondersForPoll(poll).block()).isEmpty();
    }

    @Test
    void responseStatusForPoll_whenThreeEligibleAndOnlyTwoResponded_isNotFullyResponded() {
        Poll poll = new Poll("poll-1b", "1001", "creator", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").addAll(Set.of("9001", "9002"));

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

        ReminderService service = new ReminderService(client, pollStore);
        ReminderService.PollResponseStatus status = service.responseStatusForPoll(poll).block();

        assertThat(status).isNotNull();
        assertThat(status.eligibleIds()).containsExactlyInAnyOrder("9001", "9002", "9003");
        assertThat(status.responderIds()).containsExactlyInAnyOrder("9001", "9002");
        assertThat(status.nonResponderIds()).containsExactly("9003");
        assertThat(status.everyoneEligibleResponded()).isFalse();
    }

    @Test
    void responseStatusForPoll_whenRoleScopedThreeEligibleAndOnlyTwoResponded_isNotFullyResponded() {
        Poll poll = new Poll("poll-1c", "1001", "creator", List.of("2026-04-19"), Set.of("3001"), 0L);
        poll.getSelections().get("2026-04-19").addAll(Set.of("9001", "9002"));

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

        ReminderService service = new ReminderService(client, pollStore);
        ReminderService.PollResponseStatus status = service.responseStatusForPoll(poll).block();

        assertThat(status).isNotNull();
        assertThat(status.eligibleIds()).containsExactlyInAnyOrder("9001", "9002", "9003");
        assertThat(status.responderIds()).containsExactlyInAnyOrder("9001", "9002");
        assertThat(status.nonResponderIds()).containsExactly("9003");
        assertThat(status.everyoneEligibleResponded()).isFalse();
    }

    @Test
    void responseStatusForPoll_whenUnscopedAndEveryChannelMemberVoted_isFullyResponded() {
        Poll poll = new Poll("poll-1d0", "1001", "creator", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").addAll(Set.of("9001", "9002", "9003", "9004", "9005"));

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

        ReminderService service = new ReminderService(client, pollStore);
        ReminderService.PollResponseStatus status = service.responseStatusForPoll(poll).block();

        assertThat(status).isNotNull();
        assertThat(status.eligibleIds()).containsExactlyInAnyOrder("9001", "9002", "9003", "9004", "9005");
        assertThat(status.nonResponderIds()).isEmpty();
        assertThat(status.everyoneEligibleResponded()).isTrue();
    }

    @Test
    void responseStatusForPoll_whenRoleScoped_channelMembersOnlyAndRoleFiltered() {
        Poll poll = new Poll("poll-1d", "1001", "creator", List.of("2026-04-19"), Set.of("3001"), 0L);
        poll.getSelections().get("2026-04-19").addAll(Set.of("9001", "9002"));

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

        ReminderService service = new ReminderService(client, pollStore);
        ReminderService.PollResponseStatus status = service.responseStatusForPoll(poll).block();

        assertThat(status).isNotNull();
        assertThat(status.eligibleIds()).containsExactlyInAnyOrder("9001", "9002");
        assertThat(status.nonResponderIds()).isEmpty();
        assertThat(status.everyoneEligibleResponded()).isTrue();
    }

    @Test
    void sendReminders_force_whenNonRespondersEmpty_deletesTrackedReminderAndReturnsZero() throws Exception {
        Poll poll = new Poll("poll-2", "1002", "creator", List.of("2026-04-19"), null, 0L);
        poll.setReminderMessageId("7001");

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

        when(pollStore.getChannelConfig("guild-2", "1002", ChannelConfigKeys.REMINDERS_ENABLED)).thenReturn(Optional.of("true"));
        when(pollStore.getChannelConfig("guild-2", "1002", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).thenReturn(Optional.of("24"));
        when(pollStore.getChannelConfig("guild-2", "1002", ChannelConfigKeys.REMINDERS_START_TIME)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig("guild-2", "1002", ChannelConfigKeys.REMINDERS_LAST_SENT)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig("guild-2", "1002", ChannelConfigKeys.REMINDERS_LAST_SLOT)).thenReturn(Optional.empty());

        ReminderService service = new ReminderService(client, pollStore) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll ignored) {
                return Mono.just(Set.of());
            }
        };

        assertThat(service.sendReminders(true, null).block()).isZero();
        verify(pollStore).setReminderMessageId("poll-2", null);
    }

    @Test
    void sendReminders_force_whenNonRespondersExistAndChannelMissing_returnsZero() {
        Poll poll = new Poll("poll-3", "1003", "creator", List.of("2026-04-19"), null, 0L);

        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);
        when(pollStore.openPolls()).thenReturn(List.of(poll));
        when(client.getChannelById(Snowflake.of("1003")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.just(channel))
                .thenReturn(Mono.empty());
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId().asString()).thenReturn("guild-3");
        when(pollStore.getChannelConfig("guild-3", "1003", ChannelConfigKeys.REMINDERS_ENABLED)).thenReturn(Optional.of("true"));
        when(pollStore.getChannelConfig("guild-3", "1003", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).thenReturn(Optional.of("24"));
        when(pollStore.getChannelConfig("guild-3", "1003", ChannelConfigKeys.REMINDERS_START_TIME)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig("guild-3", "1003", ChannelConfigKeys.REMINDERS_LAST_SENT)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig("guild-3", "1003", ChannelConfigKeys.REMINDERS_LAST_SLOT)).thenReturn(Optional.empty());

        ReminderService service = new ReminderService(client, pollStore) {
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
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));
        Member member = mock(Member.class);

        assertThat(service.memberMatchesRoles(member, null)).isTrue();
        assertThat(service.memberMatchesRoles(member, Set.of())).isTrue();
        verify(member, never()).getRoleIds();
    }

    @Test
    void deleteTrackedReminder_whenTrackedIdIsBlank_isANoOp() {
        Poll poll = new Poll("poll-blank-reminder", "1501", "creator", List.of("2026-04-19"), null, 0L);
        poll.setReminderMessageId("   ");

        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        PollStore pollStore = mock(PollStore.class);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        ReminderService service = new ReminderService(client, pollStore);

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
        Poll poll = new Poll("poll-blank-message", "1601", "creator", List.of("2026-04-19"), null, 0L);
        poll.setMessageId("   ");

        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        Message sent = mock(Message.class);
        when(sent.getId()).thenReturn(Snowflake.of("7007"));
        when(channel.createMessage(ArgumentMatchers.anyString())).thenReturn(createMono);
        stubEmitting(createMono, sent);

        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));

        assertThat(service.sendMentionMessages(channel, poll, Set.of("u1")).block()).isEqualTo("7007");
        verify(createMono, never()).withMessageReference(ArgumentMatchers.any(MessageReferenceData.class));
    }

    /**
     * When every mention chunk fails to send there is no message id to track, and the reminder must
     * not overwrite the tracked id with an empty one.
     */
    @Test
    void processPollReminder_whenNoReminderMessageWasSent_leavesTheTrackedIdAlone() throws Exception {
        Poll poll = new Poll("poll-no-id", "1701", "creator", List.of("2026-04-19"), null, 0L);

        PollStore pollStore = inMemoryConfigPollStore();
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);

        when(client.getChannelById(Snowflake.of("1701")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(guild.getId().asString()).thenReturn("guild-1701");

        ReminderService service = new ReminderService(client, pollStore) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll ignored) {
                return Mono.just(Set.of("u1"));
            }

            @Override
            protected Mono<String> sendMentionMessages(GuildMessageChannel target, Poll ignored, Set<String> userIds) {
                return Mono.empty();
            }
        };

        assertThat(service.processPollReminder(poll, true).block()).isEqualTo(1);
        verify(pollStore, never()).setReminderMessageId(ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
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
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));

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
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));

        List<String> chunks = service.splitMentions(orderedIds("1", "2"), 9);

        assertThat(chunks).containsExactly("<@1> <@2>");
    }

    @Test
    void splitMentions_whenChunkIsOneCharacterTooSmall_splitsBeforeTheOverflowingMention() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));

        List<String> chunks = service.splitMentions(orderedIds("1", "2"), 8);

        assertThat(chunks).containsExactly("<@1>", "<@2>");
    }

    @Test
    void splitMentions_whenSingleMentionExceedsBudget_stillEmitsItRatherThanDroppingTheUser() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));

        assertThat(service.splitMentions(orderedIds("1"), 1)).containsExactly("<@1>");
    }

    @Test
    void splitMentions_whenNoUsers_returnsNoChunks() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));

        assertThat(service.splitMentions(orderedIds(), 100)).isEmpty();
    }

    /**
     * The mention budget has to leave room for the prefix that gets prepended to every chunk, otherwise
     * a full chunk plus prefix would overflow Discord's 2000 character message limit.
     */
    @Test
    void sendMentionMessages_whenSplitting_budgetsMentionsAgainstTheRemainingMessageLimit() {
        Poll poll = new Poll("poll-budget", "1401", "creator", List.of("2026-04-19"), null, 0L);
        poll.setMessageId("9001");
        GuildMessageChannel channel = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
        AtomicInteger observedMaxLen = new AtomicInteger();

        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class)) {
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

    // ------------------------------------------------------------- config reading

    @Test
    void reminderConfig_whenChannelConfigured_readsEveryFieldFromTheStore() {
        PollStore pollStore = mock(PollStore.class);
        stubConfig(pollStore, ChannelConfigKeys.REMINDERS_ENABLED, "false");
        stubConfig(pollStore, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, "12");
        stubConfig(pollStore, ChannelConfigKeys.REMINDERS_START_TIME, "  08:00  ");
        stubConfig(pollStore, ChannelConfigKeys.REMINDERS_LAST_SENT, "1234567");
        stubConfig(pollStore, ChannelConfigKeys.REMINDERS_LAST_SLOT, "slot-a");

        ReminderService.ReminderConfig config = configFor(pollStore);

        assertThat(config.guildId()).isEqualTo("guild-1");
        assertThat(config.enabled()).isFalse();
        assertThat(config.intervalHours()).isEqualTo(12);
        assertThat(config.startTime()).isEqualTo("08:00");
        assertThat(config.lastSentEpochMs()).isEqualTo(1234567L);
        assertThat(config.lastSlot()).isEqualTo("slot-a");
    }

    @Test
    void reminderConfig_whenChannelUnconfigured_fallsBackToDailyRemindersWithNoAnchor() {
        PollStore pollStore = mock(PollStore.class);
        when(pollStore.getChannelConfig(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
                .thenReturn(Optional.empty());

        ReminderService.ReminderConfig config = configFor(pollStore);

        assertThat(config.enabled()).isTrue();
        assertThat(config.intervalHours()).isEqualTo(24);
        assertThat(config.startTime()).isNull();
        assertThat(config.lastSentEpochMs()).isNull();
        assertThat(config.lastSlot()).isNull();
    }

    @Test
    void reminderConfig_whenStoredNumbersAreGarbage_fallsBackInsteadOfFailingTheSweep() {
        PollStore pollStore = mock(PollStore.class);
        stubConfig(pollStore, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, "not-a-number");
        stubConfig(pollStore, ChannelConfigKeys.REMINDERS_LAST_SENT, "not-a-number");
        stubConfig(pollStore, ChannelConfigKeys.REMINDERS_START_TIME, "   ");

        ReminderService.ReminderConfig config = configFor(pollStore);

        assertThat(config.intervalHours()).isEqualTo(24);
        assertThat(config.lastSentEpochMs()).isNull();
        assertThat(config.startTime()).isNull();
    }

    @Test
    void reminderConfig_whenIntervalBelowOne_isClampedToASingleHour() {
        PollStore pollStore = mock(PollStore.class);
        stubConfig(pollStore, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, "0");

        assertThat(configFor(pollStore).intervalHours()).isEqualTo(1);
    }

    @Test
    void currentSlot_whenGivenAConfig_usesItsIntervalAndAnchor() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));
        ReminderService.ReminderConfig config =
                new ReminderService.ReminderConfig("guild-1", true, 6, "06:00", null, null);
        Instant anchor = Instant.parse("2026-04-17T06:00:00Z");

        assertThat(service.currentSlot(config, Instant.parse("2026-04-17T06:30:00Z")))
                .isEqualTo(Long.toString(anchor.toEpochMilli()));
        assertThat(service.currentSlot(config, Instant.parse("2026-04-17T07:30:00Z"))).isNull();
    }

    /**
     * Each subscription must re-read channel config; the snapshot map is an intra-sweep cache, not a
     * cache that may outlive the sweep, or a config change would never take effect.
     */
    @Test
    void sendReminders_whenResubscribedAfterConfigChange_readsTheNewConfigRatherThanTheOldSnapshot() {
        Poll poll = new Poll("poll-resub", "1501", "creator", List.of("2026-04-19"), null, 0L);
        PollStore pollStore = mock(PollStore.class);
        when(pollStore.openPolls()).thenReturn(List.of(poll));

        List<String> observedGuildIds = new ArrayList<>();
        AtomicInteger sweep = new AtomicInteger();

        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), pollStore) {
            @Override
            protected Mono<ReminderConfig> reminderConfig(String channelId) {
                return Mono.just(new ReminderConfig("guild-" + sweep.incrementAndGet(), false, 24, null, null, null));
            }

            @Override
            protected Mono<Integer> processPollReminder(Poll ignored, boolean force, Mono<ReminderConfig> config) {
                return config.doOnNext(value -> observedGuildIds.add(value.guildId())).thenReturn(0);
            }
        };

        Mono<Integer> sweepMono = service.sendReminders(false, null);
        sweepMono.block();
        sweepMono.block();

        assertThat(observedGuildIds).containsExactly("guild-1", "guild-2");
    }

    private static void stubConfig(PollStore pollStore, String key, String value) {
        when(pollStore.getChannelConfig("guild-1", "channel-1", key)).thenReturn(Optional.of(value));
    }

    private static ReminderService.ReminderConfig configFor(PollStore pollStore) {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), pollStore) {
            @Override
            protected Mono<String> guildIdForChannel(String channelId) {
                return Mono.just("guild-1");
            }
        };
        return service.reminderConfig("channel-1").block();
    }

    @Test
    void memberMatchesRoles_whenTargetsEmpty_allowsMember() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));
        Member member = mock(Member.class);

        assertThat(service.memberMatchesRoles(member, Set.of())).isTrue();
    }

    @Test
    void memberMatchesRoles_whenNoOverlap_rejectsMember() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));
        Member member = mock(Member.class);
        when(member.getRoleIds()).thenReturn(Set.of(Snowflake.of("5001")));

        assertThat(service.memberMatchesRoles(member, Set.of("5002"))).isFalse();
    }

    @Test
    void reminderConfig_whenIntervalAndLastSentInvalid_usesSafeFallbacks() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);
        when(guild.getId().asString()).thenReturn("guild-10");
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(client.getChannelById(Snowflake.of("1010")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(pollStore.getChannelConfig("guild-10", "1010", ChannelConfigKeys.REMINDERS_ENABLED)).thenReturn(Optional.of("true"));
        when(pollStore.getChannelConfig("guild-10", "1010", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).thenReturn(Optional.of("bad-int"));
        when(pollStore.getChannelConfig("guild-10", "1010", ChannelConfigKeys.REMINDERS_START_TIME)).thenReturn(Optional.of("  "));
        when(pollStore.getChannelConfig("guild-10", "1010", ChannelConfigKeys.REMINDERS_LAST_SENT)).thenReturn(Optional.of("bad-long"));
        when(pollStore.getChannelConfig("guild-10", "1010", ChannelConfigKeys.REMINDERS_LAST_SLOT)).thenReturn(Optional.of("slot-1"));

        ReminderService service = new ReminderService(client, pollStore);
        ReminderService.ReminderConfig config = service.reminderConfig("1010").block();

        assertThat(config).isNotNull();
        assertThat(config.enabled()).isTrue();
        assertThat(config.intervalHours()).isEqualTo(24);
        assertThat(config.startTime()).isNull();
        assertThat(config.lastSentEpochMs()).isNull();
        assertThat(config.lastSlot()).isEqualTo("slot-1");
    }

    @Test
    void currentSlot_whenNowBeforeAnchor_rollsBackToPriorSlot() {
        Instant now = Instant.parse("2026-04-17T00:30:00Z");
        String slot = ReminderService.currentSlot(6, "06:00", now);
        assertThat(slot).isNotNull();
        // "Before the anchor" means stepping back to the previous 6h slot, which is midnight - not
        // merely to some earlier instant, which is all this used to check.
        assertThat(Instant.ofEpochMilli(Long.parseLong(slot))).isEqualTo(Instant.parse("2026-04-17T00:00:00Z"));
    }

    @Test
    void currentSlot_whenStartTimeInvalid_returnsNull() {
        assertThat(ReminderService.currentSlot(6, "bad-time", Instant.parse("2026-04-17T01:00:00Z"))).isNull();
    }

    @Test
    void processPollReminder_whenRemindersDisabledForChannel_returnsZeroWithoutFurtherWork() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        Poll poll = new Poll("poll-11", "1011", "creator", List.of("2026-04-19"), null, 0L);

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ReminderService.ReminderConfig("guild-11", false, 24, null, null, null),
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
        Poll poll = new Poll("poll-12", "1012", "creator", List.of("2026-04-19"), null, 0L);

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ReminderService.ReminderConfig("guild-12", true, 24, null, null, null),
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
        Poll poll = new Poll("poll-13", "1013", "creator", List.of("2026-04-19"), null, 0L);
        when(client.getChannelById(Snowflake.of("1013")).ofType(GuildMessageChannel.class)).thenReturn(Mono.empty());

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ReminderService.ReminderConfig("guild-13", true, 24, null, null, null),
                Set.of("u1"),
                "sent-1"
        );

        assertThat(service.processPollReminder(poll, false).block()).isZero();
    }

    @Test
    void processPollReminder_whenReminderSent_persistsMessageAndTimingMetadata() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Poll poll = new Poll("poll-14", "1014", "creator", List.of("2026-04-19"), null, 0L);
        when(client.getChannelById(Snowflake.of("1014")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ReminderService.ReminderConfig("guild-14", true, 12, "06:00", null, "old-slot"),
                Set.of("u1", "u2"),
                "sent-14"
        );

        assertThat(service.processPollReminder(poll, true).block()).isEqualTo(1);
        verify(pollStore).setReminderMessageId("poll-14", "sent-14");
        verify(pollStore).setChannelConfig(
                ArgumentMatchers.eq("guild-14"),
                ArgumentMatchers.eq("1014"),
                ArgumentMatchers.eq(ChannelConfigKeys.REMINDERS_LAST_SENT),
                ArgumentMatchers.anyString()
        );
        verify(pollStore).setChannelConfig(
                ArgumentMatchers.eq("guild-14"),
                ArgumentMatchers.eq("1014"),
                ArgumentMatchers.eq(ChannelConfigKeys.REMINDERS_LAST_SLOT),
                ArgumentMatchers.eq("slot-probe")
        );
    }

    @Test
    void processPollReminder_whenCurrentSlotIsNull_skipsLastSlotPersistence() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Poll poll = new Poll("poll-14b", "1014", "creator", List.of("2026-04-19"), null, 0L);
        when(client.getChannelById(Snowflake.of("1014")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ReminderService.ReminderConfig("guild-14", true, 12, "06:00", null, "old-slot"),
                Set.of("u1", "u2"),
                "sent-14"
        ) {
            @Override
            protected String currentSlot(ReminderConfig config, Instant now) {
                return null;
            }
        };

        assertThat(service.processPollReminder(poll, true).block()).isEqualTo(1);
        verify(pollStore).setChannelConfig(
                ArgumentMatchers.eq("guild-14"),
                ArgumentMatchers.eq("1014"),
                ArgumentMatchers.eq(ChannelConfigKeys.REMINDERS_LAST_SENT),
                ArgumentMatchers.anyString()
        );
        verify(pollStore, never()).setChannelConfig(
                ArgumentMatchers.eq("guild-14"),
                ArgumentMatchers.eq("1014"),
                ArgumentMatchers.eq(ChannelConfigKeys.REMINDERS_LAST_SLOT),
                ArgumentMatchers.any()
        );
    }

    @Test
    void processPollReminder_whenReminderMessagePersistenceFails_continuesAndReturnsOne() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Poll poll = new Poll("poll-15", "1015", "creator", List.of("2026-04-19"), null, 0L);
        when(client.getChannelById(Snowflake.of("1015")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        Mockito.doThrow(new RuntimeException("persist failed"))
                .when(pollStore).setReminderMessageId("poll-15", "sent-15");

        ProbeReminderService service = new ProbeReminderService(client, pollStore,
                new ReminderService.ReminderConfig("guild-15", true, 24, null, null, null),
                Set.of("u1"),
                "sent-15"
        );

        assertThat(service.processPollReminder(poll, true).block()).isEqualTo(1);
        verify(pollStore).setChannelConfig(
                ArgumentMatchers.eq("guild-15"),
                ArgumentMatchers.eq("1015"),
                ArgumentMatchers.eq(ChannelConfigKeys.REMINDERS_LAST_SENT),
                ArgumentMatchers.anyString()
        );
        verify(pollStore, never()).setChannelConfig(
                ArgumentMatchers.eq("guild-15"),
                ArgumentMatchers.eq("1015"),
                ArgumentMatchers.eq(ChannelConfigKeys.REMINDERS_LAST_SLOT),
                ArgumentMatchers.eq("slot-probe")
        );
    }

    @Test
    void processPollReminder_whenReminderAlreadyTracked_usesResolvedChannelToDeleteItBeforeSending() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Message previousReminder = mock(Message.class);
        Poll poll = new Poll("poll-16", "1016", "creator", List.of("2026-04-19"), null, 0L);
        poll.setReminderMessageId("900016");
        MessageCreateMono createMono = completedMessageCreateMono("900017");

        when(client.getChannelById(Snowflake.of("1016")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.just(channel))
                .thenReturn(Mono.empty());
        when(channel.getMessageById(Snowflake.of("900016"))).thenReturn(Mono.just(previousReminder));
        when(previousReminder.delete()).thenReturn(Mono.empty());
        when(channel.getId()).thenReturn(Snowflake.of("1016"));
        when(channel.createMessage(ArgumentMatchers.contains("Reminder: please respond to the poll")))
                .thenReturn(createMono);

        ReminderService service = new ReminderService(client, pollStore) {
            @Override
            public Mono<Set<String>> nonRespondersForPoll(Poll ignored) {
                return Mono.just(Set.of("u1"));
            }

            @Override
            protected Mono<ReminderConfig> reminderConfig(String channelId) {
                return Mono.just(new ReminderConfig("guild-16", true, 24, null, null, null));
            }
        };

        assertThat(service.processPollReminder(poll, true).block()).isEqualTo(1);
        verify(previousReminder).delete();
        verify(pollStore).setReminderMessageId("poll-16", "900017");
    }

    @Test
    void deleteTrackedReminder_whenDeleteFails_stillClearsTrackedId() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Message message = mock(Message.class);
        Poll poll = new Poll("poll-del", "1201", "creator", List.of("2026-04-19"), null, 0L);
        poll.setReminderMessageId("1202");

        when(client.getChannelById(Snowflake.of("1201")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getMessageById(Snowflake.of("1202"))).thenReturn(Mono.just(message));
        when(message.delete()).thenReturn(Mono.error(new RuntimeException("discord denied")));

        ReminderService service = new ReminderService(client, pollStore);
        service.deleteTrackedReminder(poll).block();

        verify(pollStore).setReminderMessageId("poll-del", null);
    }

    @Test
    void deleteTrackedReminder_whenNoReminderMessageId_returnsWithoutChannelLookup() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        Poll poll = new Poll("poll-del-empty", "1203", "creator", List.of("2026-04-19"), null, 0L);

        ReminderService service = new ReminderService(client, pollStore);
        service.deleteTrackedReminder(poll).block();

        verify(client, never()).getChannelById(Snowflake.of("1203"));
        verify(pollStore, never()).setReminderMessageId("poll-del-empty", null);
    }

    @Test
    void deleteTrackedReminder_whenPersistClearFails_isNonFatal() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Message message = mock(Message.class);
        Poll poll = new Poll("poll-del2", "1211", "creator", List.of("2026-04-19"), null, 0L);
        poll.setReminderMessageId("1212");

        when(client.getChannelById(Snowflake.of("1211")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.getMessageById(Snowflake.of("1212"))).thenReturn(Mono.just(message));
        when(message.delete()).thenReturn(Mono.empty());
        Mockito.doThrow(new RuntimeException("db failed"))
                .when(pollStore)
                .setReminderMessageId("poll-del2", null);

        ReminderService service = new ReminderService(client, pollStore);
        service.deleteTrackedReminder(poll).block();

        verify(pollStore).setReminderMessageId("poll-del2", null);
    }

    @Test
    void sendMentionMessages_whenUsersEmpty_returnsEmptyMono() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Poll poll = new Poll("poll-empty", "1301", "creator", List.of("2026-04-19"), null, 0L);

        assertThat(service.sendMentionMessages(channel, poll, Set.of()).block()).isNull();
    }

    @Test
    void sendMentionMessages_whenMessageReferenceInvalid_fallsBackToChannelMessages() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono("1302");
        Poll poll = new Poll("poll-invalid-ref", "1301", "creator", List.of("2026-04-19"), null, 0L);
        poll.setMessageId("not-a-snowflake");

        when(channel.createMessage(ArgumentMatchers.contains("Reminder: please respond to the poll above")))
                .thenReturn(createMono);

        String firstId = service.sendMentionMessages(channel, poll, Set.of("u1", "u2")).block();

        assertThat(firstId).isEqualTo("1302");
    }

    @Test
    void sendMentionMessages_whenValidPollMessageId_repliesToPollMessage() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono createMono = completedMessageCreateMono("1303");
        Poll poll = new Poll("poll-reply-ref", "1301", "creator", List.of("2026-04-19"), null, 0L);
        poll.setMessageId("1304");
        when(channel.getId()).thenReturn(Snowflake.of("1301"));
        when(channel.createMessage(ArgumentMatchers.contains("Reminder: please respond to the poll above")))
                .thenReturn(createMono);

        String firstId = service.sendMentionMessages(channel, poll, Set.of("u1")).block();

        assertThat(firstId).isEqualTo("1303");
        verify(createMono).withMessageReference(ArgumentMatchers.any(MessageReferenceData.class));
    }

    @Test
    void sendMentionMessages_whenReplyWithMessageReferenceFails_fallsBackToNonReplyMessages() {
        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class));
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono failingReplyMono = failedMessageCreateMono(new RuntimeException("cannot reply"));
        MessageCreateMono fallbackMono = completedMessageCreateMono("1305");
        Poll poll = new Poll("poll-reply-fail", "1301", "creator", List.of("2026-04-19"), null, 0L);
        poll.setMessageId("1306");
        when(channel.getId()).thenReturn(Snowflake.of("1301"));
        when(channel.createMessage(ArgumentMatchers.contains("Reminder: please respond to the poll above")))
                .thenReturn(failingReplyMono)
                .thenReturn(fallbackMono);

        String firstId = service.sendMentionMessages(channel, poll, Set.of("u1")).block();

        assertThat(firstId).isEqualTo("1305");
        verify(failingReplyMono).withMessageReference(ArgumentMatchers.any(MessageReferenceData.class));
    }

    @Test
    void sendMentionMessages_whenMentionsSpanSeveralChunks_sendsEveryChunkExactlyOnce() {
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        Poll poll = new Poll("poll-chunk-retry", "1301", "creator", List.of("2026-04-19"), null, 0L);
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

        ReminderService service = new ReminderService(mock(GatewayDiscordClient.class), mock(PollStore.class)) {
            @Override
            protected List<String> splitMentions(Set<String> users, int maxLen) {
                return List.of("chunk-a", "chunk-b");
            }
        };

        assertThat(service.sendMentionMessages(channel, poll, Set.of("u1", "u2")).block()).isEqualTo("2001");
        // The second chunk carries the users who did not fit in the first message; skipping it, or
        // resending the first chunk while retrying it, are both visible to everyone in the channel.
        verify(channel, times(1)).createMessage(prefix + "chunk-a");
        verify(channel, times(2)).createMessage(prefix + "chunk-b");
    }

    @Test
    void reminderConfig_whenGuildResolutionFails_usesEmptyGuildAndDefaults() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        when(client.getChannelById(Snowflake.of("1401")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.error(new RuntimeException("guild fetch failed")));
        when(pollStore.getChannelConfig("", "1401", ChannelConfigKeys.REMINDERS_ENABLED)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig("", "1401", ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig("", "1401", ChannelConfigKeys.REMINDERS_START_TIME)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig("", "1401", ChannelConfigKeys.REMINDERS_LAST_SENT)).thenReturn(Optional.empty());
        when(pollStore.getChannelConfig("", "1401", ChannelConfigKeys.REMINDERS_LAST_SLOT)).thenReturn(Optional.empty());

        ReminderService service = new ReminderService(client, pollStore);
        ReminderService.ReminderConfig config = service.reminderConfig("1401").block();

        assertThat(config).isNotNull();
        assertThat(config.guildId()).isEqualTo("");
        assertThat(config.enabled()).isTrue();
        assertThat(config.intervalHours()).isEqualTo(24);
        assertThat(config.startTime()).isNull();
        assertThat(config.lastSentEpochMs()).isNull();
        assertThat(config.lastSlot()).isNull();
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
        private final ReminderConfig config;
        private final Set<String> nonResponders;
        private final String mentionResult;
        private final AtomicBoolean deleteCalled = new AtomicBoolean(false);

        ProbeReminderService(GatewayDiscordClient client,
                             PollStore pollStore,
                             ReminderConfig config,
                             Set<String> nonResponders,
                             String mentionResult) {
            super(client, pollStore);
            this.config = config;
            this.nonResponders = nonResponders;
            this.mentionResult = mentionResult;
        }

        @Override
        public Mono<Set<String>> nonRespondersForPoll(Poll poll) {
            return Mono.just(nonResponders);
        }

        @Override
        protected Mono<Void> deleteTrackedReminder(Poll poll) {
            deleteCalled.set(true);
            return Mono.empty();
        }

        @Override
        protected Mono<String> sendMentionMessages(GuildMessageChannel channel, Poll poll, Set<String> userIds) {
            return Mono.just(mentionResult);
        }

        @Override
        protected Mono<ReminderConfig> reminderConfig(String channelId) {
            return Mono.just(config);
        }

        @Override
        protected String currentSlot(ReminderConfig config, Instant now) {
            return "slot-probe";
        }
    }
}





