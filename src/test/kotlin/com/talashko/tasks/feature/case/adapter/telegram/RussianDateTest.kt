package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

class RussianDateTest {

    // TEST_NOW is 2026-09-15T12:00Z; São Paulo is UTC-3 all year (no DST since
    // 2019), so "today" in the display zone is 2026-09-15, 09:00 local.
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val clock = MutableClock(TEST_NOW)
    private val dates = RussianDate(clock, zone)

    private fun ok(input: String): RussianDate.Parsed.Ok {
        val parsed = dates.parseReminder(input)
        assertIs<RussianDate.Parsed.Ok>(parsed, "expected '$input' to parse, got $parsed")
        return parsed
    }

    private fun expectDate(input: String, year: Int, month: Int, day: Int) {
        val parsed = ok(input)
        assertEquals(LocalDate(year, month, day), parsed.date, "date for '$input'")
        // The reminder fires at 09:00 in São Paulo = 12:00 UTC on that day.
        assertEquals(
            Instant.parse("%04d-%02d-%02dT12:00:00Z".format(year, month, day)),
            parsed.remindAt,
            "instant for '$input'",
        )
    }

    @Test
    fun `numeric date this year`() = expectDate("20.09", 2026, 9, 20)

    @Test
    fun `numeric date with explicit year`() = expectDate("20.09.2026", 2026, 9, 20)

    @Test
    fun `numeric date with slashes`() = expectDate("20/9", 2026, 9, 20)

    @Test
    fun `worded date`() = expectDate("20 сентября", 2026, 9, 20)

    @Test
    fun `worded date with year`() = expectDate("20 сентября 2026", 2026, 9, 20)

    @Test
    fun `worded date is case-insensitive`() = expectDate("20 Сентября", 2026, 9, 20)

    @Test
    fun `a past date this year rolls to next year`() {
        // Sept 10 already passed (today is Sept 15), so no year given means 2027.
        expectDate("10.09", 2027, 9, 10)
        expectDate("10 сентября", 2027, 9, 10)
    }

    @Test
    fun `today without a time is rejected once the morning anchor has passed`() {
        // The clock stands at exactly 09:00 local: the digest anchor is no longer
        // in the future, so an untimed "today" would silently never fire - the
        // operator is told why and asked for a time or another day.
        val rejected = dates.parseReminder("15.09")
        assertIs<RussianDate.Parsed.Error>(rejected)
        assertContains(rejected.message, "утро")

        // Before the anchor (08:00 local) the same input is fine.
        clock.instant = TEST_NOW - 1.hours
        expectDate("15.09", 2026, 9, 15)
    }

    @Test
    fun `a timed reminder earlier than now is rejected, later today is fine`() {
        clock.instant = TEST_NOW + 1.hours // 10:00 local

        val rejected = dates.parseReminder("15.09 09:30")
        assertIs<RussianDate.Parsed.Error>(rejected)
        assertContains(rejected.message, "уже прошло")

        // "+0 18:00" - today at 18:00 - is the advertised way to remind later today.
        val ok = ok("+0 18:00")
        assertTrue(ok.timed)
        assertEquals(LocalDate(2026, 9, 15), ok.date)
    }

    @Test
    fun `month words are disambiguated by stem`() {
        // "март" and "май" both start with "ма"; the parser must not confuse them.
        expectDate("15 марта", 2027, 3, 15)
        expectDate("15 мая", 2027, 5, 15)
        expectDate("15 июня", 2027, 6, 15)
        expectDate("15 июля", 2027, 7, 15)
    }

    @Test
    fun `relative plus form`() = expectDate("+3", 2026, 9, 18)

    @Test
    fun `relative worded forms`() {
        expectDate("через 3 дня", 2026, 9, 18)
        expectDate("3 дня", 2026, 9, 18)
        expectDate("7 дней", 2026, 9, 22)
    }

    @Test
    fun `a bare number is rejected as ambiguous`() {
        assertIs<RussianDate.Parsed.Error>(dates.parseReminder("20"))
    }

    @Test
    fun `29 February resolves to the next leap year`() {
        // 2027 and 2026 are not leap; 2028 is. The nearest-future loop must skip
        // the invalid years instead of throwing.
        expectDate("29 февраля", 2028, 2, 29)
        expectDate("29.02", 2028, 2, 29)
    }

    @Test
    fun `impossible and unparseable inputs error out`() {
        for (bad in listOf("31.02", "мусор", "", "  ", "0.09", "20.13", "32 сентября")) {
            assertIs<RussianDate.Parsed.Error>(dates.parseReminder(bad), "'$bad' should not parse")
        }
    }

    @Test
    fun `an explicit time is parsed and marks the reminder timed`() {
        val parsed = ok("20.09 15:30")
        assertEquals(true, parsed.timed)
        assertEquals(LocalDate(2026, 9, 20), parsed.date)
        // 15:30 São Paulo = 18:30 UTC.
        assertEquals(Instant.parse("2026-09-20T18:30:00Z"), parsed.remindAt)
    }

    @Test
    fun `no time means untimed at 9am`() {
        val parsed = ok("20.09")
        assertEquals(false, parsed.timed)
        assertEquals(Instant.parse("2026-09-20T12:00:00Z"), parsed.remindAt) // 09:00 São Paulo
    }

    @Test
    fun `time works with worded and relative dates`() {
        assertEquals(Instant.parse("2026-09-20T17:00:00Z"), ok("20 сентября 14:00").remindAt) // 14:00 SP
        val relative = ok("+3 18:00")
        assertEquals(true, relative.timed)
        assertEquals(Instant.parse("2026-09-18T21:00:00Z"), relative.remindAt) // 2026-09-18 18:00 SP
    }

    @Test
    fun `a broken time is rejected`() {
        for (bad in listOf("20.09 25:00", "20.09 12:70", "20.09 :30")) {
            assertIs<RussianDate.Parsed.Error>(dates.parseReminder(bad), "'$bad' should not parse")
        }
    }

    @Test
    fun `describe shows the time only for a timed reminder`() {
        assertEquals("20 сентября 2026 в 15:30", dates.describe(Instant.parse("2026-09-20T18:30:00Z"), timed = true))
        assertContains(dates.describe(Instant.parse("2026-09-20T12:00:00Z"), timed = false), "(утром)")
    }

    @Test
    fun `the everyday words завтра and послезавтра are understood`() {
        // What the operator actually types at a "когда напомнить?" prompt.
        expectDate("завтра", 2026, 9, 16)
        expectDate("послезавтра", 2026, 9, 17)
        expectDate("Завтра", 2026, 9, 16) // input is lower-cased before parsing

        val timed = ok("завтра 15:30")
        assertTrue(timed.timed)
        assertEquals(LocalDate(2026, 9, 16), timed.date)
    }

    @Test
    fun `сегодня is understood, and refused once the morning anchor has passed`() {
        clock.instant = TEST_NOW - 1.hours // 08:00 local - the 09:00 anchor is ahead
        expectDate("сегодня", 2026, 9, 15)

        clock.instant = TEST_NOW // 09:00 local - this morning's digest has gone
        val rejected = dates.parseReminder("сегодня")
        assertIs<RussianDate.Parsed.Error>(rejected)
        assertContains(rejected.message, "утро")
    }

    @Test
    fun `format renders the Russian genitive month`() {
        assertEquals("20 сентября 2026", dates.format(LocalDate(2026, 9, 20)))
        assertEquals("1 марта 2027", dates.format(LocalDate(2027, 3, 1)))
        assertEquals("31 декабря 2026", dates.format(LocalDate(2026, 12, 31)))
    }
}
