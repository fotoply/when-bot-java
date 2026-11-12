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
import static org.assertj.core.api.Assertions.within;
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

    // ------------------------------------------------------------------ layout geometry
    //
    // Everything above asserts that *a* PNG came out. None of it can see where anything landed, so
    // the entire coordinate arithmetic - cell origins, row pitch, label column, header centring -
    // was free to change without a single failure. The constants below restate the rendered layout
    // independently of the renderer's own scale() maths: if RENDER_SCALE or a padding changes on
    // purpose, these fail loudly and get updated on purpose.

    private static final int PADDING = 22;          // scale(16)
    private static final int HEADER_HEIGHT = 73;    // scale(54)
    private static final int ROW_HEIGHT = 59;       // scale(44)
    private static final int CELL_SIZE = 54;        // scale(40)
    private static final int CELL_GAP = 11;         // scale(8)
    private static final int AVATAR_SIZE = 41;      // scale(30)
    private static final int LABEL_COLUMN_MIN = 160;
    private static final int LABEL_COLUMN_MAX = 420;

    private static final int GRID_X = PADDING + LABEL_COLUMN_MIN;
    private static final int TABLE_Y = PADDING + HEADER_HEIGHT;

    private static final Color ALL_AVAILABLE = new Color(253, 105, 222);
    private static final Color SELECTED = new Color(46, 204, 113);
    private static final Color UNSELECTED = new Color(98, 107, 117);
    private static final Color AVATAR_PLACEHOLDER = new Color(115, 127, 141);

    @Test
    void gridLayout_render_whenOneVoterAndOneDate_hasTheExactExpectedDimensions() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");

        assertThat(image.getWidth()).isEqualTo(PADDING * 2 + LABEL_COLUMN_MIN + CELL_SIZE);
        assertThat(image.getHeight()).isEqualTo(PADDING * 2 + HEADER_HEIGHT + ROW_HEIGHT);
    }

    @Test
    void gridLayout_render_whenAColumnIsAdded_widensByExactlyOneCellPlusGap() throws Exception {
        BufferedImage oneColumn = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");
        BufferedImage twoColumns = renderImage(pollWith(List.of("2026-04-19", "2026-04-20"), Set.of("u1")), "Alpha");

        assertThat(twoColumns.getWidth() - oneColumn.getWidth()).isEqualTo(CELL_SIZE + CELL_GAP);
        assertThat(twoColumns.getHeight()).isEqualTo(oneColumn.getHeight());
    }

    @Test
    void gridLayout_render_whenARowIsAdded_growsByExactlyOneRowHeight() throws Exception {
        BufferedImage oneRow = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");
        BufferedImage twoRows = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1", "u2")), "Alpha");

        assertThat(twoRows.getHeight() - oneRow.getHeight()).isEqualTo(ROW_HEIGHT);
        assertThat(twoRows.getWidth()).isEqualTo(oneRow.getWidth());
    }

    /** The label column has a floor and a ceiling; a short name sits on the floor, a long one is clamped. */
    @Test
    void gridLayout_render_whenLabelsAreLong_clampsTheLabelColumnToItsMaximum() throws Exception {
        Poll poll = pollWith(List.of("2026-04-19"), Set.of("u1"));
        BufferedImage shortLabel = renderImage(poll, "Alpha");
        BufferedImage longLabel = renderImage(poll, "A stupendously long display name that will not fit");

        assertThat(shortLabel.getWidth()).isEqualTo(PADDING * 2 + LABEL_COLUMN_MIN + CELL_SIZE);
        assertThat(longLabel.getWidth()).isEqualTo(PADDING * 2 + LABEL_COLUMN_MAX + CELL_SIZE);
    }

    /** Pins the cell origin itself: the painted square must start and stop exactly on its computed bounds. */
    @Test
    void gridLayout_render_whenACellIsPainted_occupiesExactlyItsComputedRectangle() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");
        int cellY = TABLE_Y + (ROW_HEIGHT - CELL_SIZE) / 2;

        assertThat(colorAt(image, GRID_X, cellY)).isEqualTo(ALL_AVAILABLE);
        assertThat(colorAt(image, GRID_X + CELL_SIZE - 1, cellY + CELL_SIZE - 1)).isEqualTo(ALL_AVAILABLE);

        assertThat(alphaAt(image, GRID_X - 1, cellY + CELL_SIZE / 2)).isZero();
        assertThat(alphaAt(image, GRID_X + CELL_SIZE, cellY + CELL_SIZE / 2)).isZero();
        assertThat(alphaAt(image, GRID_X + CELL_SIZE / 2, cellY - 1)).isZero();
        assertThat(alphaAt(image, GRID_X + CELL_SIZE / 2, cellY + CELL_SIZE)).isZero();
    }

    /**
     * The three cell colours carry the whole meaning of the grid, and each lands at a position the
     * column/row arithmetic decides. Checking them together pins both.
     */
    @Test
    void gridLayout_render_whenAvailabilityVaries_paintsEachCellItsMeaningColour() {
        Poll poll = new Poll("poll-colours", "channel1", "user1", List.of("2026-04-19", "2026-04-20"), null, 0L);
        poll.getSelections().get("2026-04-19").add("u1");
        poll.getSelections().get("2026-04-20").addAll(Set.of("u1", "u2"));

        BufferedImage image = renderImageOf(poll,
                new GridImageRenderer.RowProfile("u1", "Alpha", null),
                new GridImageRenderer.RowProfile("u2", "Beta", null));

        // Rows follow sorted voter order (u1, u2); columns follow the poll's date order.
        assertThat(cellColor(image, 0, 0)).isEqualTo(SELECTED);      // u1 picked 04-19, u2 did not
        assertThat(cellColor(image, 1, 0)).isEqualTo(UNSELECTED);    // u2 did not
        assertThat(cellColor(image, 0, 1)).isEqualTo(ALL_AVAILABLE); // everyone picked 04-20
        assertThat(cellColor(image, 1, 1)).isEqualTo(ALL_AVAILABLE);
    }

    /** "Cannot attend" is never an availability match, however unanimous it is. */
    @Test
    void gridLayout_render_whenEveryoneMarkedNone_leavesTheNoneColumnOutOfTheAllAvailableHighlight() {
        Poll poll = new Poll("poll-none-colour", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").add("u1");
        poll.getSelections().get(Poll.NONE).add("u1");

        BufferedImage image = renderImageOf(poll, new GridImageRenderer.RowProfile("u1", "Alpha", null));

        assertThat(cellColor(image, 0, 0)).isEqualTo(ALL_AVAILABLE);
        assertThat(cellColor(image, 0, 1)).isEqualTo(SELECTED);
    }

    @Test
    void gridLayout_render_whenNoAvatarSupplied_drawsThePlaceholderCircleAtItsComputedCentre() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");

        int avatarX = PADDING + 8;                                  // scale(6)
        int avatarY = TABLE_Y + (ROW_HEIGHT - AVATAR_SIZE) / 2;
        assertThat(colorAt(image, avatarX + AVATAR_SIZE / 2, avatarY + AVATAR_SIZE / 2))
                .isEqualTo(AVATAR_PLACEHOLDER);

        // A circle, not a square: its bounding-box corner stays empty.
        assertThat(alphaAt(image, avatarX, avatarY)).isZero();
    }

    /**
     * A date header is drawn as two centred lines. Nothing checked where that text landed, so the
     * centring and the two-line block height were both unconstrained.
     */
    @Test
    void gridHeader_render_whenColumnIsADate_centresTwoLinesOfTextInsideTheHeaderCell() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");
        int[] bounds = inkBounds(image, GRID_X, PADDING, GRID_X + CELL_SIZE, TABLE_Y);

        assertThat(bounds).as("header cell should contain drawn text").isNotNull();
        int inkCentre = (bounds[0] + bounds[2]) / 2;
        assertThat(inkCentre).isCloseTo(GRID_X + CELL_SIZE / 2, within(3));
        assertThat(bounds[1]).isGreaterThanOrEqualTo(PADDING);
        assertThat(bounds[3]).isLessThan(TABLE_Y);
    }

    /** The two-line date header must be visibly taller than the single-line fallback. */
    @Test
    void gridHeader_render_whenColumnIsNotADate_drawsASingleShorterLine() throws Exception {
        BufferedImage dateHeader = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");
        BufferedImage textHeader = renderImage(pollWith(List.of("TBD"), Set.of("u1")), "Alpha");

        int dateHeight = inkHeight(dateHeader);
        int textHeight = inkHeight(textHeader);
        assertThat(dateHeight).isGreaterThan(textHeight + 5);
    }

    /** Antialiasing is what keeps the labels legible; without the hints every edge pixel is fully on or off. */
    @Test
    void gridRender_render_whenTextIsDrawn_leavesAntialiasedEdgePixels() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");

        boolean partiallyTransparentPixel = false;
        for (int y = PADDING; y < TABLE_Y && !partiallyTransparentPixel; y++) {
            for (int x = GRID_X; x < GRID_X + CELL_SIZE; x++) {
                int alpha = alphaAt(image, x, y);
                if (alpha > 0 && alpha < 255) {
                    partiallyTransparentPixel = true;
                    break;
                }
            }
        }
        assertThat(partiallyTransparentPixel)
                .as("antialiased text should produce partially transparent edge pixels")
                .isTrue();
    }

    // ------------------------------------------------------------ drawn text and decoration
    //
    // Filled rectangles keep their colour exactly, but subpixel text antialiasing nudges the channels
    // of a glyph pixel by a point or two, so text colours are compared with a small tolerance. The
    // three text colours are far enough apart that this still tells them apart unambiguously.

    private static final Color HEADER_TEXT = new Color(195, 199, 205);
    private static final Color LABEL_TEXT = new Color(218, 221, 226);
    private static final Color PLACEHOLDER_TEXT = new Color(142, 148, 156);
    private static final int LABEL_TEXT_X = PADDING + 8 + AVATAR_SIZE + 11;  // scale(6) + avatar + scale(8)
    private static final int LABEL_BASELINE = TABLE_Y + 36;                  // y + scale(27)
    /** Scanning must begin clear of the avatar circle, but left of the text, so a label that drifts left is visible. */
    private static final int LABEL_SCAN_X = PADDING + 8 + AVATAR_SIZE + 2;

    @Test
    void gridLabels_render_whenVoterHasAName_drawsItInTheLabelColumnAtItsComputedOrigin() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");
        int[] bounds = inkBounds(image, LABEL_SCAN_X, TABLE_Y, GRID_X, TABLE_Y + ROW_HEIGHT);

        assertThat(bounds).as("voter label should be drawn").isNotNull();
        assertThat(bounds[0]).isCloseTo(LABEL_TEXT_X, within(2));
        assertThat(bounds[3]).isCloseTo(LABEL_BASELINE, within(4));
        assertTextColour(inkColor(image, LABEL_SCAN_X, TABLE_Y, GRID_X, TABLE_Y + ROW_HEIGHT), LABEL_TEXT);
    }

    @Test
    void gridLabels_render_whenNobodyHasVoted_drawsThePlaceholderRowInItsOwnColour() throws Exception {
        Poll poll = new Poll("poll-placeholder-text", "channel1", "user1", List.of("2026-04-19"), null, 0L);

        BufferedImage image = renderImageOf(poll);
        int placeholderX = PADDING + 16;  // scale(12)
        int[] bounds = inkBounds(image, placeholderX, TABLE_Y, GRID_X, TABLE_Y + ROW_HEIGHT);

        assertThat(bounds).as("placeholder row should be drawn").isNotNull();
        assertThat(bounds[0]).isCloseTo(placeholderX, within(2));
        assertTextColour(inkColor(image, placeholderX, TABLE_Y, GRID_X, TABLE_Y + ROW_HEIGHT), PLACEHOLDER_TEXT);
    }

    /**
     * Falling back to user-id labels must still produce real voter rows. Returning no rows at all
     * would silently downgrade every voter to the "(no votes yet)" placeholder.
     */
    @Test
    void gridLabels_render_whenProfilesOmitted_stillDrawsAVoterRowRatherThanThePlaceholder() throws Exception {
        Poll poll = new Poll("poll-idlabels", "channel1", "user1", List.of("2026-04-19"), null, 0L);
        poll.getSelections().get("2026-04-19").add("u1");

        BufferedImage image = ImageIO.read(new ByteArrayInputStream(GridImageRenderer.render(poll, null)));

        assertTextColour(inkColor(image, LABEL_SCAN_X, TABLE_Y, GRID_X, TABLE_Y + ROW_HEIGHT), LABEL_TEXT);
        assertThat(cellColor(image, 0, 0)).isEqualTo(ALL_AVAILABLE);
    }

    @Test
    void gridHeader_render_whenDrawn_usesTheHeaderTextColour() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");

        assertTextColour(inkColor(image, GRID_X, PADDING, GRID_X + CELL_SIZE, TABLE_Y), HEADER_TEXT);
    }

    /** With a single column every {@code c * (CELL_SIZE + CELL_GAP)} term is zero; the second column exercises it. */
    @Test
    void gridHeader_render_whenSecondColumnPresent_centresItsHeaderOverThatColumn() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19", "2026-04-20"), Set.of("u1")), "Alpha");
        int secondColumnX = GRID_X + CELL_SIZE + CELL_GAP;
        int[] bounds = inkBounds(image, secondColumnX, PADDING, secondColumnX + CELL_SIZE, TABLE_Y);

        assertThat(bounds).as("second column should have a header").isNotNull();
        assertThat((bounds[0] + bounds[2]) / 2).isCloseTo(secondColumnX + CELL_SIZE / 2, within(3));
    }

    /** Cells are separated by a real gap; without it the columns would butt together or overlap. */
    @Test
    void gridLayout_render_whenTwoColumnsPainted_leavesTheGapBetweenThemEmpty() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19", "2026-04-20"), Set.of("u1")), "Alpha");
        int cellCentreY = TABLE_Y + (ROW_HEIGHT - CELL_SIZE) / 2 + CELL_SIZE / 2;

        for (int x = GRID_X + CELL_SIZE; x < GRID_X + CELL_SIZE + CELL_GAP; x++) {
            assertThat(alphaAt(image, x, cellCentreY))
                    .as("gap column x=%d should be empty", x)
                    .isZero();
        }
    }

    /** Nothing may be painted past the final column - a phantom cell would bleed into the margin. */
    @Test
    void gridLayout_render_whenGridEnds_paintsNothingBeyondTheLastColumn() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");
        int cellCentreY = TABLE_Y + (ROW_HEIGHT - CELL_SIZE) / 2 + CELL_SIZE / 2;

        for (int x = GRID_X + CELL_SIZE; x < image.getWidth(); x++) {
            assertThat(alphaAt(image, x, cellCentreY))
                    .as("x=%d is past the last column and should be empty", x)
                    .isZero();
        }
    }

    // ------------------------------------------------------------------ skipped dates

    private static final int SKIPPED_DATES_GAP = 27;   // scale(20)
    private static final Color GAP_DOT = new Color(110, 116, 124);

    /** Sunday then Friday: Monday to Thursday are left out, so the columns sit further apart. */
    @Test
    void gridGap_render_whenDatesAreSkipped_widensThatGapOnly() throws Exception {
        BufferedImage consecutive = renderImage(pollWith(List.of("2026-11-14", "2026-11-15"), Set.of("u1")), "Alpha");
        BufferedImage skipped = renderImage(pollWith(List.of("2026-11-15", "2026-11-20"), Set.of("u1")), "Alpha");

        assertThat(consecutive.getWidth()).isEqualTo(PADDING * 2 + LABEL_COLUMN_MIN + CELL_SIZE * 2 + CELL_GAP);
        assertThat(skipped.getWidth()).isEqualTo(PADDING * 2 + LABEL_COLUMN_MIN + CELL_SIZE * 2 + SKIPPED_DATES_GAP);
    }

    @Test
    void gridGap_render_whenDatesAreSkipped_shiftsTheLaterColumnPastTheWiderGap() throws Exception {
        Poll poll = pollWith(List.of("2026-11-15", "2026-11-20"), Set.of("u1"));
        poll.getSelections().get("2026-11-20").add("u1");
        BufferedImage image = renderImage(poll, "Alpha");
        int secondColumnX = GRID_X + CELL_SIZE + SKIPPED_DATES_GAP;
        int cellY = TABLE_Y + (ROW_HEIGHT - CELL_SIZE) / 2;

        assertThat(colorAt(image, secondColumnX, cellY)).isEqualTo(ALL_AVAILABLE);
        assertThat(alphaAt(image, secondColumnX - 1, cellY + CELL_SIZE / 2)).isZero();
    }

    /** A quiet "..." sits in the header between the two columns, and the grid rows stay empty there. */
    @Test
    void gridGap_render_whenDatesAreSkipped_drawsThreeDimDotsInTheHeaderGapOnly() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-11-15", "2026-11-20"), Set.of("u1")), "Alpha");
        int gapX0 = GRID_X + CELL_SIZE;
        int gapX1 = gapX0 + SKIPPED_DATES_GAP;

        int[] bounds = inkBounds(image, gapX0, PADDING, gapX1, TABLE_Y);
        assertThat(bounds).as("the header gap should hold the dots").isNotNull();
        assertThat((bounds[0] + bounds[2]) / 2).isCloseTo((gapX0 + gapX1) / 2, within(2));
        assertThat((bounds[1] + bounds[3]) / 2).isCloseTo(PADDING + HEADER_HEIGHT / 2, within(2));
        assertThat(bounds[3] - bounds[1]).as("dots are small").isLessThanOrEqualTo(5);
        assertTextColour(inkColor(image, gapX0, PADDING, gapX1, TABLE_Y), GAP_DOT);

        int middleRow = (bounds[1] + bounds[3]) / 2;
        int dots = 0;
        boolean inDot = false;
        for (int x = gapX0; x < gapX1; x++) {
            boolean inked = alphaAt(image, x, middleRow) > 0;
            if (inked && !inDot) {
                dots++;
            }
            inDot = inked;
        }
        assertThat(dots).as("three separate dots").isEqualTo(3);

        assertThat(inkBounds(image, gapX0, TABLE_Y, gapX1, image.getHeight())).as("rows stay empty in the gap").isNull();
    }

    @Test
    void gridGap_render_whenDatesAreConsecutive_drawsNothingBetweenTheHeaders() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-11-14", "2026-11-15"), Set.of("u1")), "Alpha");

        assertThat(inkBounds(image, GRID_X + CELL_SIZE, PADDING, GRID_X + CELL_SIZE + CELL_GAP, image.getHeight())).isNull();
    }

    @Test
    void gridAvatar_render_whenPlaceholderDrawn_ringsItWithTheDarkerOutline() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");
        int avatarX = PADDING + 8;
        int avatarY = TABLE_Y + (ROW_HEIGHT - AVATAR_SIZE) / 2;
        int centreY = avatarY + AVATAR_SIZE / 2;

        int darkest = Integer.MAX_VALUE;
        for (int x = avatarX - 2; x <= avatarX + 6; x++) {
            Color pixel = colorAt(image, x, centreY);
            if (pixel.getAlpha() > 0) {
                darkest = Math.min(darkest, pixel.getRed() + pixel.getGreen() + pixel.getBlue());
            }
        }

        int fillBrightness = AVATAR_PLACEHOLDER.getRed() + AVATAR_PLACEHOLDER.getGreen() + AVATAR_PLACEHOLDER.getBlue();
        assertThat(darkest)
                .as("the outline stroke should be visibly darker than the placeholder fill")
                .isLessThan(fillBrightness - 50);
    }

    /** The avatar is clipped to a circle; unclipped it would paint the full square. */
    @Test
    void gridAvatar_render_whenRealAvatarSupplied_clipsItToTheCircle() throws Exception {
        Poll poll = pollWith(List.of("2026-04-19"), Set.of("u1"));
        byte[] png = GridImageRenderer.render(poll,
                List.of(new GridImageRenderer.RowProfile("u1", "Alpha", solidPng(new Color(255, 0, 0)))));
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));

        int avatarX = PADDING + 8;
        int avatarY = TABLE_Y + (ROW_HEIGHT - AVATAR_SIZE) / 2;
        assertThat(alphaAt(image, avatarX, avatarY))
                .as("the avatar's bounding-box corner lies outside the circle")
                .isZero();
        assertThat(colorAt(image, avatarX + AVATAR_SIZE / 2, avatarY + AVATAR_SIZE / 2))
                .isEqualTo(new Color(255, 0, 0));
    }

    /** Shape antialiasing, distinct from text antialiasing: the circle's edge must be soft. */
    @Test
    void gridAvatar_render_whenCircleDrawn_hasAntialiasedEdgePixels() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");
        int avatarX = PADDING + 8;
        int avatarY = TABLE_Y + (ROW_HEIGHT - AVATAR_SIZE) / 2;

        boolean softEdge = false;
        for (int y = avatarY; y < avatarY + AVATAR_SIZE && !softEdge; y++) {
            for (int x = avatarX; x < avatarX + AVATAR_SIZE; x++) {
                int alpha = alphaAt(image, x, y);
                if (alpha > 0 && alpha < 255) {
                    softEdge = true;
                    break;
                }
            }
        }
        assertThat(softEdge).as("circle edges should be antialiased").isTrue();
    }

    /**
     * Between the 160px floor and the 420px ceiling the label column tracks the widest name. The name
     * here is deliberately just past the floor: its text alone is narrower than 160px, so only the
     * avatar-and-padding allowance pushes it over. Dropping or negating that allowance collapses the
     * column back onto the floor, which a longer name would have masked by clearing 160px on its own.
     */
    @Test
    void gridLayout_render_whenLabelJustExceedsTheFloor_widensTheLabelColumn() throws Exception {
        Poll poll = pollWith(List.of("2026-04-19"), Set.of("u1"));
        BufferedImage shortLabel = renderImage(poll, "Al");
        BufferedImage mediumLabel = renderImage(poll, "Marguerite");

        assertThat(shortLabel.getWidth()).isEqualTo(PADDING * 2 + LABEL_COLUMN_MIN + CELL_SIZE);
        assertThat(mediumLabel.getWidth()).isGreaterThan(shortLabel.getWidth());
        assertThat(mediumLabel.getWidth()).isLessThan(PADDING * 2 + LABEL_COLUMN_MAX + CELL_SIZE);
    }

    /** Nothing may be painted below the final row either. */
    @Test
    void gridLayout_render_whenGridEnds_paintsNothingBelowTheLastRow() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");

        for (int y = TABLE_Y + ROW_HEIGHT; y < image.getHeight(); y++) {
            for (int x = GRID_X; x < GRID_X + CELL_SIZE; x++) {
                assertThat(alphaAt(image, x, y))
                        .as("(%d,%d) is below the last row and should be empty", x, y)
                        .isZero();
            }
        }
    }

    /**
     * Both lines of a date header are drawn in the same derived font, so their ink bands must be the
     * same height. Losing a font assignment leaves one line in whatever font happened to be current.
     */
    @Test
    void gridHeader_render_whenColumnIsADate_drawsBothLinesInTheSameFont() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");

        List<int[]> bands = inkBands(image, GRID_X, PADDING, GRID_X + CELL_SIZE, TABLE_Y);
        assertThat(bands).hasSize(2);
        int topHeight = bands.getFirst()[1] - bands.getFirst()[0];
        int bottomHeight = bands.getLast()[1] - bands.getLast()[0];
        assertThat(topHeight).isCloseTo(bottomHeight, within(1));
    }

    /** The single-line fallback uses that same derived font, so it matches a date line's height. */
    @Test
    void gridHeader_render_whenColumnIsNotADate_usesTheSameFontAsADateHeader() throws Exception {
        BufferedImage dateHeader = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");
        BufferedImage textHeader = renderImage(pollWith(List.of("TBD"), Set.of("u1")), "Alpha");

        List<int[]> dateBands = inkBands(dateHeader, GRID_X, PADDING, GRID_X + CELL_SIZE, TABLE_Y);
        List<int[]> textBands = inkBands(textHeader, GRID_X, PADDING, GRID_X + CELL_SIZE, TABLE_Y);

        assertThat(textBands).hasSize(1);
        int dateLineHeight = dateBands.getFirst()[1] - dateBands.getFirst()[0];
        int textLineHeight = textBands.getFirst()[1] - textBands.getFirst()[0];
        assertThat(textLineHeight).isCloseTo(dateLineHeight, within(1));
    }

    @Test
    void gridHeader_render_whenColumnIsNotADate_centresTheSingleLineInTheHeaderCell() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("TBD"), Set.of("u1")), "Alpha");
        int[] bounds = inkBounds(image, GRID_X, PADDING, GRID_X + CELL_SIZE, TABLE_Y);

        assertThat(bounds).as("fallback header should be drawn").isNotNull();
        assertThat((bounds[0] + bounds[2]) / 2).isCloseTo(GRID_X + CELL_SIZE / 2, within(3));
        int verticalCentre = (bounds[1] + bounds[3]) / 2;
        assertThat(verticalCentre).isCloseTo(PADDING + HEADER_HEIGHT / 2, within(6));
    }

    /** The date header is two separate lines, so its ink must break into two bands, not one block. */
    @Test
    void gridHeader_render_whenColumnIsADate_leavesAGapBetweenTheTwoTextLines() throws Exception {
        BufferedImage image = renderImage(pollWith(List.of("2026-04-19"), Set.of("u1")), "Alpha");

        List<int[]> bands = inkBands(image, GRID_X, PADDING, GRID_X + CELL_SIZE, TABLE_Y);

        assertThat(bands).as("day-name and date lines should be separate").hasSize(2);
        int blockTop = bands.getFirst()[0];
        int blockBottom = bands.getLast()[1];
        assertThat((blockTop + blockBottom) / 2)
                .as("the two-line block should sit centred in the header cell")
                .isCloseTo(PADDING + HEADER_HEIGHT / 2, within(6));
    }

    /** Rows of the region that contain any ink, collapsed into contiguous bands. */
    private static List<int[]> inkBands(BufferedImage image, int x0, int y0, int x1, int y1) {
        List<int[]> bands = new java.util.ArrayList<>();
        int bandStart = -1;
        for (int y = y0; y < y1; y++) {
            boolean rowHasInk = false;
            for (int x = x0; x < x1; x++) {
                if (alphaAt(image, x, y) > 0) {
                    rowHasInk = true;
                    break;
                }
            }
            if (rowHasInk && bandStart < 0) {
                bandStart = y;
            } else if (!rowHasInk && bandStart >= 0) {
                bands.add(new int[]{bandStart, y - 1});
                bandStart = -1;
            }
        }
        if (bandStart >= 0) {
            bands.add(new int[]{bandStart, y1 - 1});
        }
        return bands;
    }

    /** Subpixel antialiasing shifts a glyph pixel's channels slightly, so allow a couple of points either way. */
    private static void assertTextColour(Color actual, Color expected) {
        assertThat(actual).as("expected drawn text in %s", expected).isNotNull();
        assertThat(actual.getRed()).isCloseTo(expected.getRed(), within(8));
        assertThat(actual.getGreen()).isCloseTo(expected.getGreen(), within(8));
        assertThat(actual.getBlue()).isCloseTo(expected.getBlue(), within(8));
    }

    /** The colour of the first drawn pixel in a region. */
    private static Color inkColor(BufferedImage image, int x0, int y0, int x1, int y1) {
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                if (alphaAt(image, x, y) > 0) {
                    Color pixel = colorAt(image, x, y);
                    return new Color(pixel.getRed(), pixel.getGreen(), pixel.getBlue());
                }
            }
        }
        return null;
    }

    private static Poll pollWith(List<String> dates, Set<String> voters) {
        Poll poll = new Poll("poll-geo-" + dates.hashCode() + voters.hashCode(), "channel1", "user1", dates, null, 0L);
        poll.getSelections().get(dates.getFirst()).addAll(voters);
        return poll;
    }

    private static BufferedImage renderImage(Poll poll, String label) throws IOException {
        return renderImageOf(poll, new GridImageRenderer.RowProfile("u1", label, null));
    }

    private static BufferedImage renderImageOf(Poll poll, GridImageRenderer.RowProfile... profiles) {
        try {
            return ImageIO.read(new ByteArrayInputStream(GridImageRenderer.render(poll, List.of(profiles))));
        } catch (IOException e) {
            throw new IllegalStateException("rendered bytes were not a readable PNG", e);
        }
    }

    private static Color cellColor(BufferedImage image, int row, int column) {
        int x = GRID_X + column * (CELL_SIZE + CELL_GAP) + CELL_SIZE / 2;
        int y = TABLE_Y + row * ROW_HEIGHT + (ROW_HEIGHT - CELL_SIZE) / 2 + CELL_SIZE / 2;
        return colorAt(image, x, y);
    }

    private static Color colorAt(BufferedImage image, int x, int y) {
        return new Color(image.getRGB(x, y), true);
    }

    private static int alphaAt(BufferedImage image, int x, int y) {
        return (image.getRGB(x, y) >>> 24) & 0xFF;
    }

    /** Bounding box {minX, minY, maxX, maxY} of drawn pixels in a region, or null when it is empty. */
    private static int[] inkBounds(BufferedImage image, int x0, int y0, int x1, int y1) {
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                if (alphaAt(image, x, y) > 0) {
                    minX = Math.min(minX, x);
                    minY = Math.min(minY, y);
                    maxX = Math.max(maxX, x);
                    maxY = Math.max(maxY, y);
                }
            }
        }
        return maxX == Integer.MIN_VALUE ? null : new int[]{minX, minY, maxX, maxY};
    }

    private static int inkHeight(BufferedImage image) {
        int[] bounds = inkBounds(image, GRID_X, PADDING, GRID_X + CELL_SIZE, TABLE_Y);
        return bounds == null ? 0 : bounds[3] - bounds[1];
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


