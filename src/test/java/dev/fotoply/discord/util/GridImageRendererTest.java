package dev.fotoply.discord.util;

import dev.fotoply.discord.store.Poll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.RenderedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

class GridImageRendererTest {

    @Test
    void gridRender_render_whenNoVoters_rendersPlaceholderRow() throws Exception {
        Poll poll = new Poll("poll-empty", "channel1", "user1", List.of("2026-04-19"), null, 0L);

        byte[] png = GridImageRenderer.render(poll, List.of());

        assertThat(png).isNotEmpty();
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        assertThat(image.getHeight()).isGreaterThan(80);
    }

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
    void gridRender_render_whenProfilesNull_usesUserIdFallbacks() {
        Poll poll = new Poll("poll2b", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").addAll(Set.of("u1", "u2"));

        byte[] png = GridImageRenderer.render(poll, null);

        assertThat(png).isNotEmpty();
        assertThat(png.length).isGreaterThan(128);
    }

    @Test
    void gridRender_render_whenProfileLabelNull_usesUserIdFallbackLabel() {
        Poll poll = new Poll("poll2c", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").add("u1");

        byte[] png = GridImageRenderer.render(
                poll,
                List.of(new GridImageRenderer.RowProfile("u1", null, null))
        );

        assertThat(png).isNotEmpty();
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

    @Test
    void gridRender_render_whenNoneColumnHasVotes_expandsGridWidth() throws Exception {
        Poll withoutNone = new Poll("poll-width-a", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        withoutNone.getSelections().get("2026-04-19").add("u1");

        Poll withNone = new Poll("poll-width-b", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        withNone.getSelections().get("2026-04-19").add("u1");
        withNone.getSelections().get(Poll.NONE).add("u1");

        byte[] pngWithoutNone = GridImageRenderer.render(
                withoutNone,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", null))
        );
        byte[] pngWithNone = GridImageRenderer.render(
                withNone,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", null))
        );

        BufferedImage imageWithoutNone = ImageIO.read(new ByteArrayInputStream(pngWithoutNone));
        BufferedImage imageWithNone = ImageIO.read(new ByteArrayInputStream(pngWithNone));

        assertThat(imageWithNone.getWidth()).isGreaterThan(imageWithoutNone.getWidth());
        assertThat(imageWithNone.getHeight()).isEqualTo(imageWithoutNone.getHeight());
    }

    /**
     * A poll created with no dates at all still has to produce a legible image rather than a
     * zero-column grid, so the renderer falls back to one placeholder column.
     */
    @Test
    void gridRender_render_whenPollHasNoColumns_drawsPlaceholderColumnHeader() throws Exception {
        Poll poll = new Poll("poll-no-columns", "channel1", "user1", List.of(), null, 0L);

        byte[] png = GridImageRenderer.render(poll, List.of());

        assertThat(png).isNotEmpty();
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        assertThat(image.getWidth()).isPositive();
    }

    /**
     * A poll hydrated from the database can carry votes for a date that is no longer one of its
     * columns - legacy rows in {@code poll_votes} do exactly that. Those voters still get a row, so
     * the grid ends up with more rows than it has columns to fill.
     */
    @Test
    void gridRender_render_whenAVoterHasNoMatchingColumn_stillDrawsTheirRow() throws Exception {
        Poll poll = new Poll("poll-orphan-vote", "channel1", "user1", List.of(), null, 0L);
        poll.getSelections().put("legacy-extra-date", Set.of("u1"));

        byte[] png = GridImageRenderer.render(
                poll,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", null))
        );

        assertThat(png).isNotEmpty();
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        assertThat(image.getWidth()).isPositive();
    }

    /**
     * Nothing in {@link Poll} rejects a null date, so a null column key has to render as a
     * placeholder rather than take the whole grid down with a NullPointerException.
     */
    @Test
    void gridRender_render_whenColumnKeyIsNull_usesThePlaceholderHeader() {
        Poll poll = new Poll("poll-null-key", "channel1", "user1", Arrays.asList((String) null), null, 0L);
        poll.getSelections().get(null).add("u1");

        byte[] png = GridImageRenderer.render(
                poll,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", null))
        );

        assertThat(png).isNotEmpty();
    }

    @Test
    void gridRender_render_whenDateKeyIsBlank_usesSingleLineHeader() {
        Poll poll = new Poll("poll-blank-key", "channel1", "user1", List.of("   "), null, 0L);
        poll.getSelections().get("   ").add("u1");

        byte[] png = GridImageRenderer.render(
                poll,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", null))
        );

        assertThat(png).isNotEmpty();
    }

    @Test
    void gridRender_render_whenAvatarBytesEmpty_usesDefaultAvatarCircle() {
        Poll poll = new Poll("poll-empty-avatar", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").add("u1");

        byte[] png = GridImageRenderer.render(
                poll,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", new byte[0]))
        );

        assertThat(png).isNotEmpty();
    }

    @Test
    void gridRender_render_whenAvatarBytesDecodable_drawsTheAvatarImage() throws Exception {
        Poll poll = new Poll("poll-real-avatar", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").add("u1");

        byte[] withAvatar = GridImageRenderer.render(
                poll,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", solidPng(new Color(255, 0, 0))))
        );
        byte[] withoutAvatar = GridImageRenderer.render(
                poll,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", null))
        );

        // The avatar is clipped into the same circle as the placeholder, so the difference has to be
        // read off the pixels rather than the image dimensions.
        BufferedImage avatarImage = ImageIO.read(new ByteArrayInputStream(withAvatar));
        BufferedImage placeholderImage = ImageIO.read(new ByteArrayInputStream(withoutAvatar));
        assertThat(avatarImage.getWidth()).isEqualTo(placeholderImage.getWidth());
        assertThat(pixelsOf(avatarImage)).isNotEqualTo(pixelsOf(placeholderImage));
    }

    @Test
    void gridRender_render_whenAvatarDecodingThrows_fallsBackToDefaultAvatarCircle() throws Exception {
        Poll poll = new Poll("poll-avatar-ioerror", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").add("u1");

        try (MockedStatic<ImageIO> imageIo = Mockito.mockStatic(ImageIO.class)) {
            imageIo.when(() -> ImageIO.read(any(InputStream.class))).thenThrow(new IOException("corrupt avatar"));
            imageIo.when(() -> ImageIO.write(any(RenderedImage.class), anyString(), any(OutputStream.class)))
                    .thenAnswer(invocation -> {
                        OutputStream out = invocation.getArgument(2);
                        out.write(new byte[]{1, 2, 3, 4});
                        return true;
                    });

            byte[] png = GridImageRenderer.render(
                    poll,
                    List.of(new GridImageRenderer.RowProfile("u1", "Alpha", new byte[]{1, 2, 3, 4}))
            );

            assertThat(png).containsExactly(1, 2, 3, 4);
        }
    }

    @Test
    void gridRender_render_whenNoPngEncoderAvailable_failsLoudly() {
        Poll poll = new Poll("poll-no-encoder", "channel1", "user1", List.of("2026-04-19"), null, 0L);

        try (MockedStatic<ImageIO> imageIo = Mockito.mockStatic(ImageIO.class)) {
            imageIo.when(() -> ImageIO.write(any(RenderedImage.class), anyString(), any(OutputStream.class)))
                    .thenReturn(false);

            assertThatThrownBy(() -> GridImageRenderer.render(poll, List.of()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Failed to encode poll grid image as PNG");
        }
    }

    /** A writer that claims success but emits nothing would otherwise ship an empty attachment. */
    @Test
    void gridRender_render_whenEncoderWritesNoBytes_failsLoudly() {
        Poll poll = new Poll("poll-empty-encoding", "channel1", "user1", List.of("2026-04-19"), null, 0L);

        try (MockedStatic<ImageIO> imageIo = Mockito.mockStatic(ImageIO.class)) {
            imageIo.when(() -> ImageIO.write(any(RenderedImage.class), anyString(), any(OutputStream.class)))
                    .thenReturn(true);

            assertThatThrownBy(() -> GridImageRenderer.render(poll, List.of()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Failed to encode poll grid image as PNG");
        }
    }

    @Test
    void gridRender_render_whenEncodingThrowsIoException_wrapsTheFailure() {
        Poll poll = new Poll("poll-encoder-ioerror", "channel1", "user1", List.of("2026-04-19"), null, 0L);

        try (MockedStatic<ImageIO> imageIo = Mockito.mockStatic(ImageIO.class)) {
            imageIo.when(() -> ImageIO.write(any(RenderedImage.class), anyString(), any(OutputStream.class)))
                    .thenThrow(new IOException("disk full"));

            assertThatThrownBy(() -> GridImageRenderer.render(poll, List.of()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Failed to render poll grid image")
                    .hasRootCauseMessage("disk full");
        }
    }

    private static byte[] solidPng(Color color) throws Exception {
        BufferedImage image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0, 0, 32, 32);
        graphics.dispose();

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }

    private static int[] pixelsOf(BufferedImage image) {
        return image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
    }
}


