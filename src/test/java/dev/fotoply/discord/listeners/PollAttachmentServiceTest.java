package dev.fotoply.discord.listeners;

import dev.fotoply.discord.store.Poll;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.spec.MessageCreateFields;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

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
}

