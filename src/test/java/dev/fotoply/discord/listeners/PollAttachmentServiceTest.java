package dev.fotoply.discord.listeners;

import dev.fotoply.discord.store.Poll;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.Member;
import discord4j.core.spec.MessageCreateFields;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PollAttachmentServiceTest {

    private final PollAttachmentService service = new PollAttachmentService();

    @Test
    void buildGridImageFile_whenOpenAndViewModeList_returnsEmpty() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.LIST);
        GatewayDiscordClient client = mock(GatewayDiscordClient.class);

        Optional<Optional<MessageCreateFields.File>> file = service.buildGridImageFile(poll, Optional.empty(), client).blockOptional();

        assertThat(file).isPresent();
        assertThat(file.orElseThrow()).isEmpty();
    }

    @Test
    void buildGridImageFile_whenClosedAndViewModeList_buildsAttachment() {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19"), null, 0L);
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
        Poll poll = new Poll("poll-grid-fallback", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);
        poll.getSelections().get("2026-04-19").add("1001");

        GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
        when(client.getUserById(Snowflake.of("1001"))).thenReturn(Mono.error(new RuntimeException("user missing")));

        Optional<Optional<MessageCreateFields.File>> file = service.buildGridImageFile(poll, Optional.empty(), client).blockOptional();

        assertThat(file).isPresent();
        assertThat(file.orElseThrow()).isPresent();
    }

    @Test
    void buildGridImageFile_whenAvatarDownloadFails_stillBuildsAttachment() {
        Poll poll = new Poll("poll-grid-avatar", "channel1", "user1", List.of("2026-04-20"), null, 0L);
        poll.setViewMode(Poll.ViewMode.GRID);
        poll.getSelections().get("2026-04-20").add("1002");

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

