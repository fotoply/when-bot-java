package dev.fotoply.discord.listeners;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static dev.fotoply.discord.TestDates.date;

class WhenSetupTest {

    private static final String MAX_ROLE = "18446744073709551615";

    @Test
    void firstCustomId_roundTripsEveryCombinationOfTheState() {
        for (String role : new String[]{null, "1", "123456789012345678", MAX_ROLE}) {
            for (boolean weekends : new boolean[]{false, true}) {
                for (int page : new int[]{0, 23, 46, WhenSetup.MAX_PAGE_START}) {
                    for (LocalDate date : new LocalDate[]{null, date("2026-05-01"), date("2028-02-29")}) {
                        WhenSetup setup = new WhenSetup(role, weekends, page, date);

                        assertThat(WhenSetup.parseFirst(setup.firstCustomId())).contains(setup);
                    }
                }
            }
        }
    }

    @Test
    void lastCustomId_roundTripsAndDropsThePageStart() {
        for (String role : new String[]{null, "42", MAX_ROLE}) {
            for (boolean weekends : new boolean[]{false, true}) {
                WhenSetup setup = new WhenSetup(role, weekends, 46, date("2026-05-01"));

                assertThat(WhenSetup.parseLast(setup.lastCustomId())).contains(new WhenSetup(role, weekends, 0, date("2026-05-01")));
            }
        }
    }

    @Test
    void customIds_haveTheDocumentedShape() {
        assertThat(new WhenSetup("777", true, 23, date("2026-05-01")).firstCustomId()).isEqualTo("when:first:777:1:23:2026-05-01");
        assertThat(new WhenSetup(null, false, 0, null).firstCustomId()).isEqualTo("when:first::0:0:");
        assertThat(new WhenSetup("777", true, 23, date("2026-05-01")).lastCustomId()).isEqualTo("when:last:777:1:2026-05-01");
        assertThat(new WhenSetup(null, false, 0, null).lastCustomId()).isEqualTo("when:last::0:");
    }

    @Test
    void customIds_atMaximumFieldSizesStayWellWithinDiscordsLimitOfOneHundredCharacters() {
        WhenSetup widest = new WhenSetup(MAX_ROLE, true, WhenSetup.MAX_PAGE_START, date("2026-05-01"));

        assertThat(widest.firstCustomId()).hasSizeLessThanOrEqualTo(100).hasSize(48);
        assertThat(widest.lastCustomId()).hasSizeLessThanOrEqualTo(100).hasSize(43);
    }

    @Test
    void parseFirst_whenIdIsGarbage_isRejected() {
        List<String> garbage = List.of(
                "", "when:first", "when:first:", "when:first::::", "when:last:1:0:2026-05-01",
                "when:first:1:0:0", "when:first:1:0:0:2026-05-01:extra", "when:first:1:0:0:2026-05-01 ",
                " when:first:1:0:0:", "WHEN:FIRST:1:0:0:", "when:first:x:0:0:", "when:first:-1:0:0:",
                "when:first:123456789012345678901:0:0:", "when:first:1:2:0:", "when:first:1::0:", "when:first:1:true:0:",
                "when:first:1:0:-1:", "when:first:1:0:01:", "when:first:1:0::", "when:first:1:0:a:", "when:first:1:0:1000:",
                "when:first:1:0:0:2026-02-30", "when:first:1:0:0:2026-13-01", "when:first:1:0:0:2026-5-1", "when:first:1:0:0:20260501",
                "when:first:1:0:0:+12026-05-01", "when:first:1:0:0:2026-05-01\n");

        for (String id : garbage) {
            assertThat(WhenSetup.parseFirst(id)).as(id).isEmpty();
        }
    }

    @Test
    void parseLast_whenIdIsGarbage_isRejected() {
        List<String> garbage = List.of(
                "", "when:last", "when:last:", "when:last::0:", "when:last:1:0:", "when:first:1:0:2026-05-01",
                "when:last:1:0:2026-05-01:0", "when:last:x:0:2026-05-01", "when:last:123456789012345678901:0:2026-05-01",
                "when:last:1:2:2026-05-01", "when:last:1::2026-05-01", "when:last:1:0:2026-02-30", "when:last:1:0:2026-13-01",
                "when:last:1:0:2026-5-01", "when:last:1:0:2026-05-01 ", "when:last:1:0:0:2026-05-01");

        for (String id : garbage) {
            assertThat(WhenSetup.parseLast(id)).as(id).isEmpty();
        }
    }

    @Test
    void constructor_whenAFieldCouldNotBeEncoded_isRejected() {
        assertThatThrownBy(() -> new WhenSetup("abc", false, 0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WhenSetup("", false, 0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WhenSetup("123456789012345678901", false, 0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WhenSetup(null, false, -1, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WhenSetup(null, false, 1000, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void withers_changeOnlyTheNamedField() {
        WhenSetup setup = new WhenSetup("7", true, 23, date("2026-05-01"));

        assertThat(setup.withPageStart(46)).isEqualTo(new WhenSetup("7", true, 46, date("2026-05-01")));
        assertThat(setup.withFirstDate(date("2026-05-02"))).isEqualTo(new WhenSetup("7", true, 23, date("2026-05-02")));
    }
}
