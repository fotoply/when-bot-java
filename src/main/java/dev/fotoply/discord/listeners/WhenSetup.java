package dev.fotoply.discord.listeners;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.util.DateUtil;
import discord4j.common.util.Snowflake;
import org.jspecify.annotations.Nullable;

import java.time.LocalDate;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Everything a /when setup needs to remember between interactions. The state travels in the custom
 * ids of the two select menus, so nothing is kept in memory and a setup survives restarts.
 * <p>
 * Ids look like {@code when:first:<roleId>:<w 0|1>:<pageStart>:<firstDate>} and
 * {@code when:last:<roleId>:<w 0|1>:<firstDate>}; role and dates may be empty on the first menu
 * (nothing chosen yet). Discord caps custom ids at 100 characters; the field limits below keep the
 * longest id at 48. Parsing is strict: anything that does not match exactly is rejected.
 *
 * @param roleId       the role to ping, a snowflake of at most 20 digits, or null
 * @param weekendsOnly whether only Fridays, Saturdays and Sundays are on offer
 * @param pageStart    index of the first entry of the visible first-date page, 0 to {@link #MAX_PAGE_START}
 * @param firstDate    the chosen first date, or null while none is chosen
 */
public record WhenSetup(@Nullable String roleId, boolean weekendsOnly, int pageStart, @Nullable LocalDate firstDate) {

    public static final int MAX_PAGE_START = 999;

    public static final String SERVER_ONLY = "The /when command only works in a server.";
    public static final String EVERYONE_REFUSED = "@everyone cannot be used as the role. "
            + "Leave the role out to ask everyone who can see this channel.";

    private static final String ROLE = "(\\d{1,20})?";
    private static final String WEEKENDS = "([01])";
    private static final String DATE = "(\\d{4}-\\d{2}-\\d{2})";
    private static final Pattern FIRST_ID = Pattern.compile(
            Pattern.quote(InteractionIds.WHEN_FIRST_PREFIX) + ROLE + ":" + WEEKENDS + ":(0|[1-9]\\d{0,2}):" + DATE + "?");
    private static final Pattern LAST_ID = Pattern.compile(
            Pattern.quote(InteractionIds.WHEN_LAST_PREFIX) + ROLE + ":" + WEEKENDS + ":" + DATE);

    public WhenSetup {
        if (roleId != null && !roleId.matches("\\d{1,20}")) {
            throw new IllegalArgumentException("Role id must be 1-20 digits: " + roleId);
        }
        if (pageStart < 0 || pageStart > MAX_PAGE_START) {
            throw new IllegalArgumentException("Page start out of range: " + pageStart);
        }
    }

    /** The state carried by a first-date menu id, or empty when the id is not a valid one. */
    public static Optional<WhenSetup> parseFirst(String customId) {
        Matcher matcher = FIRST_ID.matcher(customId);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String dateText = matcher.group(4);
        Optional<LocalDate> date = DateUtil.parseIso(dateText);
        if (dateText != null && date.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new WhenSetup(matcher.group(1), "1".equals(matcher.group(2)),
                Integer.parseInt(matcher.group(3)), date.orElse(null)));
    }

    /** The state carried by a last-date menu id (which always has a first date), or empty. */
    public static Optional<WhenSetup> parseLast(String customId) {
        Matcher matcher = LAST_ID.matcher(customId);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        return DateUtil.parseIso(matcher.group(3))
                .map(date -> new WhenSetup(matcher.group(1), "1".equals(matcher.group(2)), 0, date));
    }

    public String firstCustomId() {
        return InteractionIds.WHEN_FIRST_PREFIX + roleOrEmpty() + ":" + weekendsFlag() + ":" + pageStart + ":" + dateOrEmpty();
    }

    /** Without a first date the id ends in an empty date; such an id is only ever on a disabled menu. */
    public String lastCustomId() {
        return InteractionIds.WHEN_LAST_PREFIX + roleOrEmpty() + ":" + weekendsFlag() + ":" + dateOrEmpty();
    }

    /** Discord gives the @everyone role the id of its guild; it is no role to ping, so a setup must not carry it. */
    public static boolean isEveryone(@Nullable String roleId, Optional<Snowflake> guildId) {
        return roleId != null && guildId.map(Snowflake::asString).filter(roleId::equals).isPresent();
    }

    public WhenSetup withPageStart(int newPageStart) {
        return new WhenSetup(roleId, weekendsOnly, newPageStart, firstDate);
    }

    public WhenSetup withFirstDate(LocalDate newFirstDate) {
        return new WhenSetup(roleId, weekendsOnly, pageStart, newFirstDate);
    }

    private String roleOrEmpty() {
        return roleId == null ? "" : roleId;
    }

    private String weekendsFlag() {
        return weekendsOnly ? "1" : "0";
    }

    private String dateOrEmpty() {
        return firstDate == null ? "" : DateUtil.formatIso(firstDate);
    }
}
