package dev.fotoply.discord.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ConfigValuesTest {

    @Test
    void configDelay_parseDelayMillis_whenMinutesAndSuffixesProvided_supportsAllFormats() {
        assertEquals(300_000L, ConfigValues.parseDelayMillis("5"));
        assertEquals(30_000L, ConfigValues.parseDelayMillis("30s"));
        assertEquals(300_000L, ConfigValues.parseDelayMillis("5m"));
        assertEquals(3_600_000L, ConfigValues.parseDelayMillis("1h"));
        assertEquals(86_400_000L, ConfigValues.parseDelayMillis("1d"));
        assertEquals(300_000L, ConfigValues.parseDelayMillis(" 5M "));
    }

    @Test
    void configDelay_parseDelayMillis_whenZeroProvided_allowsAcrossFormats() {
        assertEquals(0L, ConfigValues.parseDelayMillis("0"));
        assertEquals(0L, ConfigValues.parseDelayMillis("0s"));
        assertEquals(0L, ConfigValues.parseDelayMillis("0m"));
        assertEquals(0L, ConfigValues.parseDelayMillis("0h"));
        assertEquals(0L, ConfigValues.parseDelayMillis("0d"));
    }

    @Test
    void configDelay_parseDelayMillis_whenValueInvalid_returnsNull() {
        assertNull(ConfigValues.parseDelayMillis(null));
        assertNull(ConfigValues.parseDelayMillis(""));
        assertNull(ConfigValues.parseDelayMillis("   "));
        assertNull(ConfigValues.parseDelayMillis("abc"));
        assertNull(ConfigValues.parseDelayMillis("10x"));
        assertNull(ConfigValues.parseDelayMillis("9223372036854775808"));
        assertNull(ConfigValues.parseDelayMillis("9223372036854775808h"));
    }

    /**
     * Unchecked multiplication would wrap these back round: 213503982335 days comes out as roughly
     * 9.5 hours, which is positive and would sail through the "delay must be above zero" check.
     */
    @Test
    void configDelay_parseDelayMillis_whenValueOverflowsMillis_returnsNull() {
        assertNull(ConfigValues.parseDelayMillis("213503982335d"));
        assertNull(ConfigValues.parseDelayMillis("153722867280913"));
        assertEquals(Long.MAX_VALUE / 86_400_000L * 86_400_000L, ConfigValues.parseDelayMillis((Long.MAX_VALUE / 86_400_000L) + "d"));
    }

    @Test
    void configStartTime_normalizeStartTime_whenTopOfHourOrClear_acceptsValue() {
        assertEquals("08:00", ConfigValues.normalizeStartTime("08:00"));
        assertEquals("00:00", ConfigValues.normalizeStartTime("00:00"));
        assertEquals("clear", ConfigValues.normalizeStartTime("clear"));
        assertEquals("clear", ConfigValues.normalizeStartTime("  ClEaR  "));
    }

    @Test
    void configStartTime_normalizeStartTime_whenValueNotTopOfHour_rejectsValue() {
        assertNull(ConfigValues.normalizeStartTime("08:30"));
        assertNull(ConfigValues.normalizeStartTime("08:59"));
        assertNull(ConfigValues.normalizeStartTime("24:00"));
        assertNull(ConfigValues.normalizeStartTime("invalid"));
        assertNull(ConfigValues.normalizeStartTime(null));
        assertNull(ConfigValues.normalizeStartTime(""));
        assertNull(ConfigValues.normalizeStartTime("   "));
    }
}


