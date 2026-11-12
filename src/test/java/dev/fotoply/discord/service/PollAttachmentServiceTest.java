package dev.fotoply.discord.service;

import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.GridImageRenderer.RowProfile;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.User;
import discord4j.core.spec.MessageCreateFields;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static dev.fotoply.discord.TestDates.dates;
import static dev.fotoply.discord.TestDates.date;

class PollAttachmentServiceTest {

    private final PollAttachmentService service = new PollAttachmentService();

    @TempDir
    Path tempDir;

    @Test
    void buildGridImageFile_whenOpenAndViewModeList_returnsEmpty() {
        Poll poll = new Poll("poll1", "channel1", "user1", dates("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.LIST);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Optional<Optional<MessageCreateFields.File>> file = service.buildGridImageFile(poll, Optional.empty(), client).blockOptional();

        assertThat(file).isPresent();
        assertThat(file.orElseThrow()).isEmpty();
    }

    @Test
    void buildGridImageFile_whenClosedAndViewModeList_buildsAttachment() {
        Poll poll = new Poll("poll1", "channel1", "user1", dates("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.LIST);
        poll.setClosed(true);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Optional<Optional<MessageCreateFields.File>> file = service.buildGridImageFile(poll, Optional.empty(), client).blockOptional();

        assertThat(file).isPresent();
        assertThat(file.orElseThrow()).isPresent();
        assertThat(file.orElseThrow().orElseThrow().name()).isEqualTo("poll-grid.png");
    }

    @Test
    void normalizeLabel_whenValueContainsSlash_ignoresSlashForCounting() {
        String label = PollAttachmentService.normalizeLabel("Alpha / Beta Gamma", "fallback");

        assertThat(label).isEqualTo("Alpha / Beta");
    }

    @Test
    void normalizeLabel_whenFirstFifteenIsShorter_prefersFirstFifteenCharacters() {
        String label = PollAttachmentService.normalizeLabel("Extraordinary Name Here", "fallback");

        assertThat(label).isEqualTo("Extraordinary N");
    }

    @Test
    void normalizeLabel_whenNullOrBlank_returnsFallback() {
        assertThat(PollAttachmentService.normalizeLabel(null, "fallback")).isEqualTo("fallback");
        assertThat(PollAttachmentService.normalizeLabel("    ", "fallback")).isEqualTo("fallback");
    }

    @Test
    void buildGridImageFile_whenUserLookupFails_usesIdFallbackAndStillBuildsAttachment() {
        Poll poll = new Poll("poll-grid-fallback", "channel1", "user1", dates("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);
        poll.addVote(date("2026-04-19"), "1001");

        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        when(client.getUserById(Snowflake.of("1001"))).thenReturn(Mono.error(new RuntimeException("user missing")));

        Optional<Optional<MessageCreateFields.File>> file = service.buildGridImageFile(poll, Optional.empty(), client).blockOptional();

        assertThat(file).isPresent();
        assertThat(file.orElseThrow()).isPresent();
    }

    // ------------------------------------------------------- avatar download

    @Test
    void fetchAvatarBytes_whenUrlMissingOrBlank_skipsTheDownloadAndYieldsNoBytes() {
        assertThat(service.fetchAvatarBytes(null).block()).isEmpty();
        assertThat(service.fetchAvatarBytes("").block()).isEmpty();
        assertThat(service.fetchAvatarBytes("   ").block()).isEmpty();
    }

    @Test
    void fetchAvatarBytes_whenUrlReadable_returnsTheFullContent() throws Exception {
        Path avatar = tempDir.resolve("avatar.png");
        byte[] content = {1, 2, 3, 4, 5};
        Files.write(avatar, content);

        Optional<byte[]> bytes = service.fetchAvatarBytes(avatar.toUri().toString()).block();

        assertThat(bytes).isPresent();
        assertThat(bytes.orElseThrow()).isEqualTo(content);
    }

    @Test
    void fetchAvatarBytes_whenUrlUnreadable_yieldsNoBytesInsteadOfFailing() {
        Path missing = tempDir.resolve("absent.png");

        assertThat(service.fetchAvatarBytes(missing.toUri().toString()).block()).isEmpty();
    }

    /**
     * A server that accepts the connection and then never answers is the stalled-CDN case: without
     * timeouts the download, and the poll refresh waiting on it, would hang forever.
     */
    @Test
    void fetchAvatarBytes_whenServerNeverResponds_givesUpAfterTheDownloadTimeout() throws Exception {
        PollAttachmentService impatient = new PollAttachmentService() {
            @Override
            protected Duration avatarDownloadTimeout() {
                return Duration.ofMillis(300);
            }
        };

        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            String url = "http://127.0.0.1:" + silent.getLocalPort() + "/avatar.png";
            long started = System.nanoTime();

            Optional<byte[]> bytes = impatient.fetchAvatarBytes(url).block(Duration.ofSeconds(4));

            assertThat(bytes).isEmpty();
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(PollAttachmentService.AVATAR_READ_TIMEOUT);
        }
    }

    @Test
    void avatarTimeouts_areBoundedAndTheOverallCapCoversConnectAndRead() {
        assertThat(PollAttachmentService.AVATAR_CONNECT_TIMEOUT).isPositive();
        assertThat(PollAttachmentService.AVATAR_READ_TIMEOUT).isPositive();
        assertThat(service.avatarDownloadTimeout()).isEqualTo(Duration.ofSeconds(10));
    }

    // ------------------------------------------------------- profile resolution

    @Test
    void resolveGridProfiles_whenGuildMemberResolves_usesDisplayNameAndDownloadedAvatar() throws Exception {
        Path avatar = tempDir.resolve("member-avatar.png");
        byte[] content = {9, 8, 7};
        Files.write(avatar, content);

        Poll poll = pollWithVoters("poll-member", "1001");
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class);
        Member member = mock(Member.class);
        when(client.getGuildById(Snowflake.of("2001"))).thenReturn(Mono.just(guild));
        when(guild.getMemberById(Snowflake.of("1001"))).thenReturn(Mono.just(member));
        when(member.getDisplayName()).thenReturn("Alpha Beta Gamma");
        when(member.getEffectiveAvatarUrl()).thenReturn(avatar.toUri().toString());

        List<RowProfile> rows = service.resolveGridProfiles(poll, Optional.of(Snowflake.of("2001")), client).block();

        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().userId()).isEqualTo("1001");
        assertThat(rows.getFirst().label()).isEqualTo("Alpha Beta");
        assertThat(rows.getFirst().avatarBytes()).isEqualTo(content);
    }

    @Test
    void resolveGridProfiles_whenMemberLookupFails_fallsBackToTheGlobalUserProfile() {
        Poll poll = pollWithVoters("poll-user-fallback", "1001");
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class);
        User user = mock(User.class);
        when(client.getGuildById(Snowflake.of("2001"))).thenReturn(Mono.just(guild));
        when(guild.getMemberById(Snowflake.of("1001"))).thenReturn(Mono.error(new RuntimeException("no member")));
        when(client.getUserById(Snowflake.of("1001"))).thenReturn(Mono.just(user));
        when(user.getGlobalName()).thenReturn(Optional.of("Global Name"));
        when(user.getAvatarUrl()).thenReturn(null);

        List<RowProfile> rows = service.resolveGridProfiles(poll, Optional.of(Snowflake.of("2001")), client).block();

        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().label()).isEqualTo("Global Name");
        assertThat(rows.getFirst().avatarBytes()).isNull();
    }

    @Test
    void resolveGridProfiles_whenUserHasNoGlobalName_labelsWithTheUsername() {
        Poll poll = pollWithVoters("poll-username", "1001");
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        User user = mock(User.class);
        when(client.getUserById(Snowflake.of("1001"))).thenReturn(Mono.just(user));
        when(user.getGlobalName()).thenReturn(Optional.empty());
        when(user.getUsername()).thenReturn("plainuser");
        when(user.getAvatarUrl()).thenReturn("");

        List<RowProfile> rows = service.resolveGridProfiles(poll, Optional.empty(), client).block();

        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().label()).isEqualTo("plainuser");
    }

    @Test
    void resolveGridProfiles_whenUserLookupAlsoFails_fallsBackToTheRawUserId() {
        Poll poll = pollWithVoters("poll-id-fallback", "1001");
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        when(client.getUserById(Snowflake.of("1001"))).thenReturn(Mono.error(new RuntimeException("no user")));

        List<RowProfile> rows = service.resolveGridProfiles(poll, Optional.empty(), client).block();

        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().userId()).isEqualTo("1001");
        assertThat(rows.getFirst().label()).isEqualTo("1001");
        assertThat(rows.getFirst().avatarBytes()).isNull();
    }

    @Test
    void resolveGridProfiles_whenSeveralVoters_emitsOneRowPerVoterInSortedOrder() {
        Poll poll = pollWithVoters("poll-many", "1003", "1001", "1002");
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        for (String userId : List.of("1001", "1002", "1003")) {
            when(client.getUserById(Snowflake.of(userId))).thenReturn(Mono.error(new RuntimeException("no user")));
        }

        List<RowProfile> rows = service.resolveGridProfiles(poll, Optional.empty(), client).block();

        assertThat(rows).extracting(RowProfile::userId).containsExactly("1001", "1002", "1003");
    }

    @Test
    void resolveGridProfiles_whenPollHasNoVoters_resolvesToAnEmptyRowList() {
        Poll poll = new Poll("poll-empty", "channel1", "user1", dates("2026-04-19"), null, 0L);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);

        assertThat(service.resolveGridProfiles(poll, Optional.empty(), client).block()).isEmpty();
    }

    private static Poll pollWithVoters(String pollId, String... userIds) {
        Poll poll = new Poll(pollId, "channel1", "user1", dates("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);
        for (String userId : userIds) {
            poll.addVote(date("2026-04-19"), userId);
        }
        return poll;
    }

    @Test
    void buildGridImageFile_whenAvatarDownloadFails_stillBuildsAttachment() {
        Poll poll = new Poll("poll-grid-avatar", "channel1", "user1", dates("2026-04-20"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);
        poll.addVote(date("2026-04-20"), "1002");

        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        Guild guild = mock(Guild.class);
        Member member = mock(Member.class);
        when(client.getGuildById(Snowflake.of("2001"))).thenReturn(Mono.just(guild));
        when(guild.getMemberById(Snowflake.of("1002"))).thenReturn(Mono.just(member));
        when(member.getDisplayName()).thenReturn("   ");
        when(member.getEffectiveAvatarUrl()).thenReturn("http://[");

        Optional<Optional<MessageCreateFields.File>> file = service
                .buildGridImageFile(poll, Optional.of(Snowflake.of("2001")), client)
                .blockOptional();

        assertThat(file).isPresent();
        assertThat(file.orElseThrow()).isPresent();
    }
}

