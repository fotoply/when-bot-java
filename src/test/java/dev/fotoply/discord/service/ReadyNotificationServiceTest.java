package dev.fotoply.discord.service;

import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.spec.MessageCreateMono;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReadyNotificationServiceTest {

    private ReadyNotificationService service;

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.stop();
        }
    }

    @Test
    void readyNotify_onPollActivity_whenEveryoneResponded_schedulesPendingSend() {
        PollStore pollStore = mock(PollStore.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p1");
        when(pollStore.findById("p1")).thenReturn(Optional.of(poll));

        service = new TestReadyNotificationService(pollStore, reminderService, true, 60_000L);
        service.onPollActivity("p1").block();

        assertThat(service.hasPending("p1")).isTrue();
    }

    @Test
    void readyNotify_onPollActivity_whenFiveOfSixEligibleResponded_doesNotSchedule() {
        PollStore pollStore = mock(PollStore.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        reminderService.setResponseStatus(new ReminderService.PollResponseStatus(
                Set.of("u1", "u2", "u3", "u4", "u5", "u6"),
                Set.of("u1", "u2", "u3", "u4", "u5"),
                Set.of("u6")
        ));
        Poll poll = testPoll("p1b");
        when(pollStore.findById("p1b")).thenReturn(Optional.of(poll));

        service = new TestReadyNotificationService(pollStore, reminderService, true, 60_000L);
        service.onPollActivity("p1b").block();

        assertThat(service.hasPending("p1b")).isFalse();
    }

    @Test
    void readyNotify_onPollActivity_whenParticipationRegresses_cancelsPendingSend() {
        PollStore pollStore = mock(PollStore.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p2");
        when(pollStore.findById("p2")).thenReturn(Optional.of(poll));

        service = new TestReadyNotificationService(pollStore, reminderService, true, 60_000L);
        service.onPollActivity("p2").block();
        assertThat(service.hasPending("p2")).isTrue();

        reminderService.setNonResponders(Set.of("u2"));
        service.onPollActivity("p2").block();

        assertThat(service.hasPending("p2")).isFalse();
    }

    @Test
    void readyNotify_onPollActivity_whenPollClosed_clearsPendingSend() {
        PollStore pollStore = mock(PollStore.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p3");
        when(pollStore.findById("p3")).thenReturn(Optional.of(poll));

        service = new TestReadyNotificationService(pollStore, reminderService, true, 60_000L);
        service.onPollActivity("p3").block();
        assertThat(service.hasPending("p3")).isTrue();

        poll.setClosed(true);
        service.onPollActivity("p3").block();

        assertThat(service.hasPending("p3")).isFalse();
    }

    @Test
    void readyNotify_onPollActivity_whenAlreadyNotified_doesNotSchedule() {
        PollStore pollStore = mock(PollStore.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p4");
        poll.setReadyNotifiedAt(123L);
        when(pollStore.findById("p4")).thenReturn(Optional.of(poll));

        service = new TestReadyNotificationService(pollStore, reminderService, true, 60_000L);
        service.onPollActivity("p4").block();

        assertThat(service.hasPending("p4")).isFalse();
    }

    @Test
    void readyNotify_onPollActivity_whenReadyFlagRegresses_clearsFlagAndAllowsReschedule() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of("u2"));
        Poll poll = testPoll("p5");
        poll.setReadyNotifiedAt(456L);
        when(pollStore.findById("p5")).thenReturn(Optional.of(poll));

        service = new TestReadyNotificationService(pollStore, reminderService, true, 60_000L);
        service.onPollActivity("p5").block();

        verify(pollStore).setReadyNotifiedAt(eq("p5"), eq((Long) null));
        assertThat(service.hasPending("p5")).isFalse();

        poll.setReadyNotifiedAt(null);
        reminderService.setNonResponders(Set.of());
        service.onPollActivity("p5").block();

        assertThat(service.hasPending("p5")).isTrue();
    }

    @Test
    void readyNotify_onPollActivity_whenReadyFlagClearThrows_isNonFatal() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of("u2"));
        Poll poll = testPoll("p5b");
        poll.setReadyNotifiedAt(999L);
        when(pollStore.findById("p5b")).thenReturn(Optional.of(poll));
        doThrow(new RuntimeException("write failed")).when(pollStore).setReadyNotifiedAt(eq("p5b"), eq((Long) null));

        service = new TestReadyNotificationService(pollStore, reminderService, true, 60_000L);
        service.onPollActivity("p5b").block();

        verify(pollStore).setReadyNotifiedAt(eq("p5b"), eq((Long) null));
        assertThat(service.hasPending("p5b")).isFalse();
    }

    @Test
    void readyNotify_onPollActivity_whenNotificationsDisabled_doesNotSchedule() {
        PollStore pollStore = mock(PollStore.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p6");
        when(pollStore.findById("p6")).thenReturn(Optional.of(poll));

        service = new TestReadyNotificationService(pollStore, reminderService, false, 60_000L);
        service.onPollActivity("p6").block();

        assertThat(service.hasPending("p6")).isFalse();
    }

    @Test
    void readyNotify_onPollActivity_whenPollMissing_isNoOp() {
        PollStore pollStore = mock(PollStore.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        when(pollStore.findById("missing")).thenReturn(Optional.empty());

        service = new TestReadyNotificationService(pollStore, reminderService, true, 60_000L);
        service.onPollActivity("missing").block();

        assertThat(service.hasPending("missing")).isFalse();
    }

    @Test
    void readyNotify_sendReadyIfStillValid_whenPollMissing_isNoOp() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        when(pollStore.findById("missing")).thenReturn(Optional.empty());

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);
        localService.sendReadyIfStillValid("missing").block();
        localService.stop();
    }

    @Test
    void readyNotify_sendReadyIfStillValid_whenEveryoneResponded_updatesReadyFlag() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p7");
        when(pollStore.findById("p7")).thenReturn(Optional.of(poll));
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.empty());

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);
        localService.sendReadyIfStillValid("p7").block();

        verify(pollStore).setReadyNotifiedAt(eq("p7"), org.mockito.ArgumentMatchers.anyLong());
        localService.stop();
    }

    @Test
    void readyNotify_sendReadyIfStillValid_whenChannelSendPathUsed_createsNotificationMessage() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p7x");
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        when(pollStore.findById("p7x")).thenReturn(Optional.of(poll));
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.then()).thenReturn(Mono.empty());

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);
        localService.sendReadyIfStillValid("p7x").block();

        verify(channel).createMessage("All set <@creator> everyone has responded.");
        verify(pollStore).setReadyNotifiedAt(eq("p7x"), anyLong());
        localService.stop();
    }

    @Test
    void readyNotify_sendReadyIfStillValid_whenReadyFlagWriteThrows_isNonFatal() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p7y");
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        when(pollStore.findById("p7y")).thenReturn(Optional.of(poll));
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.then()).thenReturn(Mono.empty());
        doThrow(new RuntimeException("cannot persist ready timestamp"))
                .when(pollStore)
                .setReadyNotifiedAt(eq("p7y"), anyLong());

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);
        localService.sendReadyIfStillValid("p7y").block();

        verify(pollStore).setReadyNotifiedAt(eq("p7y"), anyLong());
        localService.stop();
    }

    @Test
    void readyNotify_sendReadyIfStillValid_whenChannelCreateFails_swallowsError() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p7z");
        GuildMessageChannel channel = mock(GuildMessageChannel.class);
        MessageCreateMono createMono = mock(MessageCreateMono.class);
        when(pollStore.findById("p7z")).thenReturn(Optional.of(poll));
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(channel.createMessage(anyString())).thenReturn(createMono);
        when(createMono.then()).thenReturn(Mono.error(new RuntimeException("send failed")));

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);
        localService.sendReadyIfStillValid("p7z").block();

        verify(pollStore, never()).setReadyNotifiedAt(eq("p7z"), anyLong());
        localService.stop();
    }

    @Test
    void readyNotify_sendReadyIfStillValid_whenPollClosed_isNoOp() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p7b");
        poll.setClosed(true);
        when(pollStore.findById("p7b")).thenReturn(Optional.of(poll));

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);
        localService.sendReadyIfStillValid("p7b").block();
        localService.stop();
    }

    @Test
    void readyNotify_sendReadyIfStillValid_whenNonRespondersRemain_doesNotSetReadyFlag() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of("u2"));
        Poll poll = testPoll("p7c");
        when(pollStore.findById("p7c")).thenReturn(Optional.of(poll));

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);
        localService.sendReadyIfStillValid("p7c").block();

        org.mockito.Mockito.verify(pollStore, org.mockito.Mockito.never())
                .setReadyNotifiedAt(eq("p7c"), org.mockito.ArgumentMatchers.anyLong());
        localService.stop();
    }

    @Test
    void readyNotify_onPollActivity_whenNoEligibleMembers_doesNotSchedule() {
        PollStore pollStore = mock(PollStore.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        reminderService.setResponseStatus(new ReminderService.PollResponseStatus(Set.of(), Set.of(), Set.of()));
        Poll poll = testPoll("p7d");
        when(pollStore.findById("p7d")).thenReturn(Optional.of(poll));

        service = new TestReadyNotificationService(pollStore, reminderService, true, 60_000L);
        service.onPollActivity("p7d").block();

        assertThat(service.hasPending("p7d")).isFalse();
    }

    @Test
    void readyNotify_readyConfig_whenGuildLookupFails_returnsDefaults() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p8");
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.empty());

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);
        ReadyNotificationService.ReadyConfig config = localService.readyConfig(poll).block();

        assertThat(config).isNotNull();
        assertThat(config.enabled()).isTrue();
        assertThat(config.delayMs()).isEqualTo(300_000L);
        localService.stop();
    }

    @Test
    void readyNotify_readyConfig_whenConfiguredDelayInvalid_usesDefaultDelay() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p9");
        GuildMessageChannel channel = mock(GuildMessageChannel.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        when(guild.getId().asString()).thenReturn("guild-9");
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(pollStore.getChannelConfig("guild-9", "1001", ChannelConfigKeys.READY_ENABLED)).thenReturn(Optional.of("false"));
        when(pollStore.getChannelConfig("guild-9", "1001", ChannelConfigKeys.READY_DELAY_MS)).thenReturn(Optional.of("not-a-number"));

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);
        ReadyNotificationService.ReadyConfig config = localService.readyConfig(poll).block();

        assertThat(config).isNotNull();
        assertThat(config.enabled()).isFalse();
        assertThat(config.delayMs()).isEqualTo(300_000L);
        localService.stop();
    }

    @Test
    void readyNotify_readyConfig_whenConfiguredDelayBelowMinimum_clampsToOneSecond() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p10");
        GuildMessageChannel channel = mock(GuildMessageChannel.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        when(guild.getId().asString()).thenReturn("guild-10");
        when(channel.getGuild()).thenReturn(Mono.just(guild));
        when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
        when(pollStore.getChannelConfig("guild-10", "1001", ChannelConfigKeys.READY_ENABLED)).thenReturn(Optional.of("true"));
        when(pollStore.getChannelConfig("guild-10", "1001", ChannelConfigKeys.READY_DELAY_MS)).thenReturn(Optional.of("10"));

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);
        ReadyNotificationService.ReadyConfig config = localService.readyConfig(poll).block();

        assertThat(config).isNotNull();
        assertThat(config.delayMs()).isEqualTo(1_000L);
        localService.stop();
    }

    @Test
    void readyNotify_guildIdForChannel_whenChannelLookupErrors_returnsEmptyString() {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        when(client.getChannelById(Snowflake.of("4040")).ofType(GuildMessageChannel.class))
                .thenReturn(Mono.error(new RuntimeException("lookup failed")));

        ReadyNotificationService localService = new ReadyNotificationService(pollStore, reminderService, client);

        assertThat(localService.guildIdForChannel("4040").block()).isEqualTo("");
        localService.stop();
    }

    @Test
    void readyNotify_onPollActivity_whenScheduledSendRuns_invokesSendPath() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p-scheduled");
        when(pollStore.findById("p-scheduled")).thenReturn(Optional.of(poll));

        CapturingReadyNotificationService scheduledService = new CapturingReadyNotificationService(
                pollStore,
                reminderService,
                client,
                Mono.empty()
        );
        service = scheduledService;

        service.onPollActivity("p-scheduled").block();
        Thread.sleep(40L);

        assertThat(scheduledService.sendCalls()).isGreaterThan(0);
    }

    @Test
    void readyNotify_onPollActivity_whenScheduledSendErrors_staysNonFatal() throws Exception {
        PollStore pollStore = mock(PollStore.class);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);
        FakeReminderService reminderService = new FakeReminderService(Set.of());
        Poll poll = testPoll("p-scheduled-fail");
        when(pollStore.findById("p-scheduled-fail")).thenReturn(Optional.of(poll));

        CapturingReadyNotificationService scheduledService = new CapturingReadyNotificationService(
                pollStore,
                reminderService,
                client,
                Mono.error(new RuntimeException("scheduled send failed"))
        );
        service = scheduledService;

        service.onPollActivity("p-scheduled-fail").block();
        Thread.sleep(40L);

        assertThat(scheduledService.sendCalls()).isGreaterThan(0);
    }

    private static Poll testPoll(String pollId) {
        return new Poll(pollId, "1001", "creator", List.of("2026-04-17"), null, System.currentTimeMillis());
    }


    private static class FakeReminderService extends ReminderService {
        private PollResponseStatus responseStatus;

        FakeReminderService(Set<String> nonResponders) {
            super(null, null);
            this.responseStatus = statusFromNonResponders(Objects.requireNonNull(nonResponders));
        }

        void setNonResponders(Set<String> nonResponders) {
            this.responseStatus = statusFromNonResponders(Objects.requireNonNull(nonResponders));
        }

        void setResponseStatus(PollResponseStatus responseStatus) {
            this.responseStatus = Objects.requireNonNull(responseStatus);
        }

        private static PollResponseStatus statusFromNonResponders(Set<String> nonResponders) {
            LinkedHashSet<String> eligible = new LinkedHashSet<>();
            eligible.add("u1");
            eligible.addAll(nonResponders);

            LinkedHashSet<String> responders = new LinkedHashSet<>(eligible);
            responders.removeAll(nonResponders);
            return new PollResponseStatus(Set.copyOf(eligible), Set.copyOf(responders), Set.copyOf(nonResponders));
        }

        @Override
        public Mono<PollResponseStatus> responseStatusForPoll(Poll poll) {
            return Mono.just(responseStatus);
        }
    }

    private static class TestReadyNotificationService extends ReadyNotificationService {
        private final boolean enabled;
        private final long delayMs;

        TestReadyNotificationService(PollStore pollStore, ReminderService reminderService, boolean enabled, long delayMs) {
            super(pollStore, reminderService, null);
            this.enabled = enabled;
            this.delayMs = delayMs;
        }

        @Override
        Mono<ReadyConfig> readyConfig(Poll poll) {
            return Mono.just(new ReadyConfig(enabled, delayMs));
        }
    }

    private static final class CapturingReadyNotificationService extends ReadyNotificationService {
        private final AtomicInteger sendCalls = new AtomicInteger(0);
        private final Mono<Void> sendResult;

        private CapturingReadyNotificationService(PollStore pollStore,
                                                  ReminderService reminderService,
                                                  GatewayDiscordClient client,
                                                  Mono<Void> sendResult) {
            super(pollStore, reminderService, client);
            this.sendResult = sendResult;
        }

        @Override
        Mono<ReadyConfig> readyConfig(Poll poll) {
            return Mono.just(new ReadyConfig(true, 1L));
        }

        @Override
        protected Mono<Void> sendReadyIfStillValid(String pollId) {
            sendCalls.incrementAndGet();
            return sendResult;
        }

        private int sendCalls() {
            return sendCalls.get();
        }
    }
}

