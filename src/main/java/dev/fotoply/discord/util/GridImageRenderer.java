package dev.fotoply.discord.util;

import dev.fotoply.discord.store.Poll;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class GridImageRenderer {

    private static final double RENDER_SCALE = 1.35;
    private static final int PADDING = scale(16);
    private static final int HEADER_HEIGHT = scale(54);
    private static final int ROW_HEIGHT = scale(44);
    private static final int CELL_SIZE = scale(40);
    private static final int CELL_GAP = scale(8);
    /** Space between two columns whose dates are not consecutive, wide enough for the gap dots. */
    private static final int SKIPPED_DATES_GAP = scale(20);
    private static final int GAP_DOT_SIZE = scale(3);
    private static final int GAP_DOT_SPACING = scale(5);
    private static final Color GAP_DOT_COLOR = new Color(110, 116, 124);
    private static final int AVATAR_SIZE = scale(30);
    private static final int LABEL_FONT_SIZE = scale(14);
    private static final int HEADER_FONT_SIZE = scale(13);
    private static final float HEADER_CELL_FONT_SIZE = Math.max(11f, scale(11));
    private static final DateTimeFormatter HEADER_DATE = DateTimeFormatter.ofPattern("dd/MM", Locale.ENGLISH);

    private GridImageRenderer() {
    }

    public static byte[] render(Poll poll, List<RowProfile> profiles) {
        List<String> voterIds = poll.voters().stream().sorted().toList();
        List<RowProfile> rows = alignProfiles(voterIds, profiles);

        boolean includeNoneColumn = !poll.getSelections().getOrDefault(Poll.NONE, Set.of()).isEmpty();
        List<String> columnKeys = new ArrayList<>(poll.getRealDates());
        if (includeNoneColumn) {
            columnKeys.add(Poll.NONE);
        }

        int rowCount = Math.max(1, rows.size());
        int colCount = Math.max(1, columnKeys.size());

        Font labelFont = new Font(Font.SANS_SERIF, Font.BOLD, LABEL_FONT_SIZE);
        Font headerFont = new Font(Font.SANS_SERIF, Font.BOLD, HEADER_FONT_SIZE);
        int rowLabelWidth = estimateRowLabelWidth(rows, labelFont);
        int gridX = PADDING + rowLabelWidth;
        int[] columnX = columnPositions(columnKeys, colCount, gridX);
        int gridWidth = columnX[colCount - 1] + CELL_SIZE - gridX;
        int gridHeight = rowCount * ROW_HEIGHT;
        int width = PADDING * 2 + rowLabelWidth + gridWidth;
        int height = PADDING * 2 + HEADER_HEIGHT + gridHeight;

        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        applyQualityHints(g);

        int tableY = PADDING + HEADER_HEIGHT;

        for (int c = 0; c < colCount; c++) {
            int x = columnX[c];
            if (c > 0 && isSkippedDatesGap(columnKeys, c)) {
                drawGapDots(g, x - SKIPPED_DATES_GAP / 2, PADDING + HEADER_HEIGHT / 2);
            }
            g.setColor(new Color(195, 199, 205));
            String key = columnKeys.size() > c ? columnKeys.get(c) : "-";
            drawHeaderCell(g, headerFont, key, x, PADDING, CELL_SIZE, HEADER_HEIGHT);
        }

        g.setFont(labelFont);
        for (int r = 0; r < rowCount; r++) {
            int y = tableY + r * ROW_HEIGHT;

            if (rows.size() > r) {
                RowProfile row = rows.get(r);
                drawAvatar(g, row.avatarBytes(), PADDING + scale(6), y + (ROW_HEIGHT - AVATAR_SIZE) / 2, AVATAR_SIZE);
                g.setColor(new Color(218, 221, 226));
                g.drawString(row.label(), PADDING + scale(6) + AVATAR_SIZE + scale(8), y + scale(27));
            } else {
                g.setColor(new Color(142, 148, 156));
                g.drawString("(no votes yet)", PADDING + scale(12), y + scale(27));
            }

            for (int c = 0; c < colCount; c++) {
                int x = columnX[c];
                boolean on = false;
                boolean all = false;
                if (rows.size() > r && columnKeys.size() > c) {
                    String uid = rows.get(r).userId();
                    String key = columnKeys.get(c);
                    on = poll.getSelections().getOrDefault(key, Set.of()).contains(uid);
                    all = isAllAvailableColumn(poll, key);
                }

                if (all) {
                    g.setColor(new Color(253, 105, 222));
                } else if (on) {
                    g.setColor(new Color(46, 204, 113));
                } else {
                    g.setColor(new Color(98, 107, 117));
                }

                int cellY = y + (ROW_HEIGHT - CELL_SIZE) / 2;
                g.fillRect(x, cellY, CELL_SIZE, CELL_SIZE);
            }
        }

        g.dispose();

        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            boolean written = ImageIO.write(image, "png", output);
            byte[] png = output.toByteArray();
            if (!written || png.length == 0) {
                throw new IllegalStateException("Failed to encode poll grid image as PNG");
            }
            return png;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to render poll grid image", e);
        }
    }

    /**
     * Left edge of every column. Columns sit {@link #CELL_GAP} apart, except where the poll skips
     * dates between two columns: there the gap widens to make room for the subtle gap dots.
     */
    private static int[] columnPositions(List<String> columnKeys, int colCount, int gridX) {
        int[] xs = new int[colCount];
        int x = gridX;
        for (int c = 0; c < colCount; c++) {
            if (c > 0) {
                x += CELL_SIZE + (isSkippedDatesGap(columnKeys, c) ? SKIPPED_DATES_GAP : CELL_GAP);
            }
            xs[c] = x;
        }
        return xs;
    }

    /** Only asked for c >= 1, which means there are at least two real columns, so both keys exist. */
    private static boolean isSkippedDatesGap(List<String> columnKeys, int c) {
        return DateUtil.isGapBetween(columnKeys.get(c - 1), columnKeys.get(c));
    }

    /** Three small, dim dots centred on ({@code centreX}, {@code centreY}): a quiet "...". */
    private static void drawGapDots(Graphics2D g, int centreX, int centreY) {
        g.setColor(GAP_DOT_COLOR);
        int top = centreY - GAP_DOT_SIZE / 2;
        for (int i = -1; i <= 1; i++) {
            int dotCentreX = centreX + i * GAP_DOT_SPACING;
            g.fillOval(dotCentreX - GAP_DOT_SIZE / 2, top, GAP_DOT_SIZE, GAP_DOT_SIZE);
        }
    }

    private static List<RowProfile> alignProfiles(List<String> voterIds, List<RowProfile> profiles) {
        if (voterIds.isEmpty()) {
            return List.of();
        }

        if (profiles == null || profiles.isEmpty()) {
            return voterIds.stream().map(id -> new RowProfile(id, id, null)).toList();
        }

        List<RowProfile> ordered = new ArrayList<>();
        for (String id : voterIds) {
            RowProfile found = null;
            for (RowProfile profile : profiles) {
                if (profile.userId().equals(id)) {
                    found = profile;
                    break;
                }
            }
            if (found == null) {
                ordered.add(new RowProfile(id, id, null));
            } else {
                String label = found.label() == null || found.label().isBlank() ? id : found.label();
                ordered.add(new RowProfile(id, label, found.avatarBytes()));
            }
        }
        return ordered;
    }

    /** Only reached for a drawn row, so {@link Poll#voters()} is never empty here. */
    private static boolean isAllAvailableColumn(Poll poll, String key) {
        if (Poll.NONE.equals(key)) {
            return false;
        }
        return poll.getSelections().getOrDefault(key, Set.of()).containsAll(poll.voters());
    }

    private static int estimateRowLabelWidth(List<RowProfile> rows, Font font) {
        BufferedImage probe = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = probe.createGraphics();
        applyQualityHints(g);
        g.setFont(font);
        FontMetrics metrics = g.getFontMetrics();
        int max = 160;
        for (RowProfile row : rows) {
            max = Math.max(max, metrics.stringWidth(row.label()) + AVATAR_SIZE + scale(26));
        }
        g.dispose();
        return Math.min(420, max);
    }

    private static void drawHeaderCell(Graphics2D g, Font baseFont, String key, int x, int y, int width, int height) {
        if (key != null && !key.isBlank() && !Poll.NONE.equals(key)) {
            try {
                LocalDate date = LocalDate.parse(key);
                String top = DateUtil.dayShort(date);
                String bottom = date.format(HEADER_DATE);

                Font topFont = baseFont.deriveFont(Font.BOLD, HEADER_CELL_FONT_SIZE);
                Font bottomFont = baseFont.deriveFont(Font.BOLD, HEADER_CELL_FONT_SIZE);
                FontMetrics topMetrics = g.getFontMetrics(topFont);
                FontMetrics bottomMetrics = g.getFontMetrics(bottomFont);

                int gap = scale(2);
                int blockHeight = topMetrics.getAscent() + bottomMetrics.getAscent() + gap;
                int startY = y + Math.max(0, (height - blockHeight) / 2);

                g.setFont(topFont);
                int topX = x + (width - topMetrics.stringWidth(top)) / 2;
                int topY = startY + topMetrics.getAscent();
                g.drawString(top, topX, topY);

                g.setFont(bottomFont);
                int bottomX = x + (width - bottomMetrics.stringWidth(bottom)) / 2;
                int bottomY = topY + gap + bottomMetrics.getAscent();
                g.drawString(bottom, bottomX, bottomY);
                return;
            } catch (DateTimeParseException _) {
                // Fall through to single-line draw for non-date headers.
            }
        }

        g.setFont(baseFont.deriveFont(Font.BOLD, HEADER_CELL_FONT_SIZE));
        FontMetrics metrics = g.getFontMetrics();
        String text = key == null ? "-" : key;
        int tx = x + (width - metrics.stringWidth(text)) / 2;
        int ty = y + ((height - metrics.getHeight()) / 2) + metrics.getAscent();
        g.drawString(text, tx, ty);
    }

    private static void drawAvatar(Graphics2D g, byte[] avatarBytes, int x, int y, int size) {
        Shape clip = g.getClip();
        g.setClip(new java.awt.geom.Ellipse2D.Double(x, y, size, size));

        BufferedImage avatar = null;
        if (avatarBytes != null && avatarBytes.length > 0) {
            try {
                avatar = ImageIO.read(new java.io.ByteArrayInputStream(avatarBytes));
            } catch (IOException _) {
                avatar = null;
            }
        }

        if (avatar != null) {
            g.drawImage(avatar, x, y, size, size, null);
        } else {
            g.setColor(new Color(115, 127, 141));
            g.fillOval(x, y, size, size);
        }

        g.setClip(clip);
        g.setColor(new Color(44, 49, 56));
        g.drawOval(x, y, size, size);
    }

    private static void applyQualityHints(Graphics2D graphics) {
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
    }

    private static int scale(int value) {
        return Math.max(1, (int) Math.round(value * RENDER_SCALE));
    }

    public record RowProfile(String userId, String label, byte[] avatarBytes) {
    }
}




