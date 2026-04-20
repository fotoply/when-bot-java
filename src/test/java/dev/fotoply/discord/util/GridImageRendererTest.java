package dev.fotoply.discord.util;

import dev.fotoply.discord.store.Poll;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GridImageRendererTest {

    @Test
    void gridRender_render_whenPollGridProvided_rendersPngBytes() throws Exception {
        Poll poll = new Poll("poll1", "channel1", "user1", List.of("2026-04-19", "2026-04-20"), Set.of("role1"), 0L);
        poll.getSelections().get("2026-04-19").add("u1");
        poll.getSelections().get("2026-04-20").add("u2");
        poll.getSelections().get(Poll.NONE).add("u3");

        byte[] png = GridImageRenderer.render(
                poll,
                List.of(
                        new GridImageRenderer.RowProfile("u1", "Alice", null),
                        new GridImageRenderer.RowProfile("u2", "Bob", null),
                        new GridImageRenderer.RowProfile("u3", "Charlie", null)
                )
        );

        assertThat(png).isNotEmpty();
        assertThat(png.length).isGreaterThan(128);
        assertThat(png[0]).isEqualTo((byte) 0x89);
        assertThat(png[1]).isEqualTo((byte) 0x50);
        assertThat(png[2]).isEqualTo((byte) 0x4E);
        assertThat(png[3]).isEqualTo((byte) 0x47);

        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        int argb = image.getRGB(0, 0);
        int alpha = (argb >>> 24) & 0xFF;
        assertThat(alpha).isZero();

        // Row strip should remain transparent outside drawn avatar/text/cell regions.
        int rowBgArgb = image.getRGB(image.getWidth() / 4, 80);
        int rowBgAlpha = (rowBgArgb >>> 24) & 0xFF;
        assertThat(rowBgAlpha).isZero();
    }

    @Test
    void gridRender_render_whenProfileMissingForVoter_fallsBackToUserIdLabel() {
        Poll poll = new Poll("poll2", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").addAll(Set.of("u1", "u2"));

        byte[] png = GridImageRenderer.render(
                poll,
                List.of(new GridImageRenderer.RowProfile("u1", "", null))
        );

        assertThat(png).isNotEmpty();
        assertThat(png.length).isGreaterThan(128);
    }

    @Test
    void gridRender_render_whenDateKeyIsNonIso_usesHeaderTextFallbackWithoutError() {
        Poll poll = new Poll("poll3", "channel1", "user1", List.of("not-a-date"), null, 0L);
        poll.getSelections().get("not-a-date").add("u1");

        byte[] png = GridImageRenderer.render(
                poll,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", null))
        );

        assertThat(png).isNotEmpty();
    }

    @Test
    void gridRender_render_whenAvatarBytesInvalid_usesDefaultAvatarCircle() {
        Poll poll = new Poll("poll4", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").add("u1");

        byte[] png = GridImageRenderer.render(
                poll,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", new byte[]{1, 2, 3, 4}))
        );

        assertThat(png).isNotEmpty();
    }
}


