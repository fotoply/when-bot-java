package dev.fotoply.discord;

import dev.fotoply.discord.util.DateUtil;

import java.time.LocalDate;

public final class InteractionIds {
    /** Ids of the /when menus are {@code when:first:<state>} / {@code when:last:<state>}; the bare ids are from older versions. */
    public static final String WHEN_FIRST = "when:first";
    public static final String WHEN_LAST = "when:last";
    public static final String WHEN_FIRST_PREFIX = WHEN_FIRST + ":";
    public static final String WHEN_LAST_PREFIX = WHEN_LAST + ":";

    /**
     * Toggle buttons are {@code when:toggle:<pollId>:<yyyy-MM-dd>} or {@code when:toggle:<pollId>:__none__}.
     * Polls that are open keep buttons with these ids, so the format must not change.
     */
    public static final String TOGGLE_PREFIX = "when:toggle:";
    /** The last part of the toggle button id for "none of these dates". */
    public static final String TOGGLE_NONE_VALUE = "__none__";
    public static final String TOGGLE_ALL_PREFIX = "when:toggleAll:";
    public static final String VIEW_PREFIX = "when:view:";
    public static final String CLOSE_PREFIX = "when:close:";

    public static final String NAV_FIRST_PREV = "__nav:first:prev__";
    public static final String NAV_FIRST_NEXT = "__nav:first:next__";

    private InteractionIds() {
    }

    public static String toggleDateId(String pollId, LocalDate date) {
        return TOGGLE_PREFIX + pollId + ":" + DateUtil.formatIso(date);
    }

    public static String toggleNoneId(String pollId) {
        return TOGGLE_PREFIX + pollId + ":" + TOGGLE_NONE_VALUE;
    }
}
