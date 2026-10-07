package com.talashko.tasks.feature.case.adapter.telegram

import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.number
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Parses the free-text answer to "напомнить?" into a reminder instant, and
 * formats dates back to Russian for confirmation.
 *
 * A reminder is anchored at 09:00 in the DISPLAY zone on the target day - "on
 * that day, in the morning". Storage is still UTC; this only decides which
 * instant "20 сентября" means.
 *
 * The single rule worth stating up front (feature-case.md section 5): when the
 * year is omitted, the nearest FUTURE occurrence is chosen. A silently guessed
 * year is the error that surfaces months later when a reminder never comes, so
 * the caller must always echo the resolved date back for confirmation - which
 * the intake summary step does.
 */
class RussianDate(
    private val clock: Clock,
    private val zone: TimeZone,
    private val reminderHour: Int = 9,
) {
    sealed interface Parsed {
        /** [timed] is true when the input carried an explicit time of day. */
        data class Ok(val remindAt: Instant, val date: LocalDate, val timed: Boolean) : Parsed
        data class Error(val message: String) : Parsed
    }

    fun parseReminder(input: String): Parsed {
        val text = input.trim().lowercase().replace(Regex("\\s+"), " ")
        if (text.isEmpty()) return err()

        // Split off an optional trailing "HH:MM". No time -> 09:00, digest.
        val timeMatch = WITH_TIME.matchEntire(text)
        val datePart = timeMatch?.groupValues?.get(1) ?: text
        val timed = timeMatch != null
        val hour = timeMatch?.groupValues?.get(2)?.toInt() ?: reminderHour
        val minute = timeMatch?.groupValues?.get(3)?.toInt() ?: 0
        if (hour !in 0..23 || minute !in 0..59) return err()

        val date = parseRelative(datePart)
            ?: parseNumeric(datePart)
            ?: parseWorded(datePart)
            ?: return err()

        // A reminder in the past would never fire usefully: an untimed "today"
        // entered after 09:00 has already missed this morning's digest, and a
        // timed moment before now would ping immediately. Both are operator
        // mistakes - reject with the reason instead of silently accepting.
        val remindAt = date.atTime(hour, minute).toInstant(zone)
        if (remindAt <= clock.now()) return pastErr(timed)

        return Parsed.Ok(remindAt = remindAt, date = date, timed = timed)
    }

    /** A reminder [days] from today, at the 09:00 digest anchor (untimed). */
    fun reminderInDays(days: Int): Instant =
        today().plusDaysSafe(days).atTime(reminderHour, 0).toInstant(zone)

    /**
     * True when [instant] is no longer in the future. [parseReminder] already
     * rejects a past moment at INPUT time; this is for the second check at SAVE
     * time, in the one flow (the case intake) where a confirm step sits between
     * the two and can straddle 09:00.
     */
    fun missed(instant: Instant): Boolean = instant <= clock.now()

    /** 00:00 today in the display zone - the inclusive lower bound of "today". */
    fun startOfToday(): Instant = today().atTime(0, 0).toInstant(zone)

    /**
     * 00:00 [daysFromToday] days from today, display zone. Used as the EXCLUSIVE
     * upper bound of a day range: end of today is `startOfDay(1)`, a week from
     * now is `startOfDay(7)`. Anchoring on the local calendar day (not "now +
     * 24h") is what makes "на этой неделе" mean whole days, not a rolling window.
     */
    fun startOfDay(daysFromToday: Int): Instant =
        today().plusDaysSafe(daysFromToday).atTime(0, 0).toInstant(zone)

    /**
     * "15.09.2026" - today in the display zone. Written to a client's
     * last_contact_date when a case closes: a fixed numeric shape the recency
     * analytics can parse, unlike the free-text intake dates.
     */
    fun todayNumeric(): String = today().let { "%02d.%02d.%04d".format(it.day, it.month.number, it.year) }

    /** "20 сентября 2026". */
    fun format(date: LocalDate): String = "${date.day} ${GENITIVE[date.month.number - 1]} ${date.year}"

    fun format(instant: Instant): String = format(instant.toLocalDateTime(zone).date)

    /** "20 сентября 2026 в 15:30" for a timed reminder, "... (утром)" otherwise. */
    fun describe(instant: Instant, timed: Boolean): String {
        val ldt = instant.toLocalDateTime(zone)
        val date = format(ldt.date)
        return if (timed) "$date в %02d:%02d".format(ldt.hour, ldt.minute) else "$date (утром)"
    }

    // --- parsing strategies ----------------------------------------------

    private fun today(): LocalDate = clock.now().toLocalDateTime(zone).date

    /**
     * "+3", "через 3 дня", "3 дня". A bare "3" is deliberately NOT relative -
     * it could just as well mean the 3rd, and a silent guess is the failure this
     * whole module is written to avoid. It falls through to the other parsers
     * and, matching nothing, becomes an error asking for a clearer format.
     */
    private fun parseRelative(text: String): LocalDate? {
        // "завтра" is the most natural thing to type at a "когда напомнить?" prompt.
        WORD_OFFSETS[text]?.let { return today().plusDaysSafe(it) }
        val match = RELATIVE.matchEntire(text) ?: return null
        // One of the two capture groups holds the number; the other is empty.
        val days = match.groupValues[1].ifEmpty { match.groupValues[2] }.toIntOrNull() ?: return null
        return today().plusDaysSafe(days)
    }

    /** "20.09", "20.09.2026", "20/9". */
    private fun parseNumeric(text: String): LocalDate? {
        val match = NUMERIC.matchEntire(text) ?: return null
        val day = match.groupValues[1].toInt()
        val month = match.groupValues[2].toIntOrNull() ?: return null
        if (month !in 1..12) return null
        val year = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull()
        return resolve(day, month, year)
    }

    /** "20 сентября", "20 сентября 2026". */
    private fun parseWorded(text: String): LocalDate? {
        val match = WORDED.matchEntire(text) ?: return null
        val day = match.groupValues[1].toInt()
        val month = monthFromWord(match.groupValues[2]) ?: return null
        val year = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull()
        return resolve(day, month, year)
    }

    /**
     * Builds a valid date, resolving an omitted year to the nearest future one.
     * The loop rather than a single `+1` is what makes "29 февраля" land on the
     * next leap year instead of throwing.
     */
    private fun resolve(day: Int, month: Int, year: Int?): LocalDate? {
        if (year != null) return dateOrNull(year, month, day)

        val today = today()
        var y = today.year
        repeat(9) {
            val candidate = dateOrNull(y, month, day)
            if (candidate != null && candidate >= today) return candidate
            y++
        }
        return null
    }

    private fun err() = Parsed.Error(
        "Не понял. Примеры: «завтра», «20.09», «20 сентября», «+3». Со временем: «20.09 15:30», «+3 18:00».",
    )

    private fun pastErr(timed: Boolean) = Parsed.Error(
        if (timed) {
            "Это время уже прошло. Укажи время позже текущего («+0 18:00» — сегодня в 18:00) или другой день («+1 15:00»)."
        } else {
            "Без времени напоминание приходит утром в $reminderHour:00, а это утро уже прошло — оно бы не сработало. " +
                "Укажи время («+0 18:00» — сегодня в 18:00) или другой день («+1», «20.10»)."
        },
    )

    private companion object {
        // The date part, then optionally a space and a trailing "HH:MM".
        val WITH_TIME = Regex("""(.+?) (\d{1,2}):(\d{2})""")

        // Either "+N", or "N дн[я|ей]" optionally prefixed with "через".
        val WORD_OFFSETS = mapOf("сегодня" to 0, "завтра" to 1, "послезавтра" to 2)

        val RELATIVE = Regex("""(?:\+(\d{1,3}))|(?:(?:через )?(\d{1,3}) (?:д|дн|дня|дней|день))""")
        val NUMERIC = Regex("""(\d{1,2})[./](\d{1,2})(?:[./](\d{4}))?""")
        val WORDED = Regex("""(\d{1,2}) ([а-яё]+)(?: (\d{4}))?""")

        val GENITIVE = listOf(
            "января", "февраля", "марта", "апреля", "мая", "июня",
            "июля", "августа", "сентября", "октября", "ноября", "декабря",
        )

        // Ordered so that a longer, more specific stem is tried before a prefix
        // of it: "мар" (март) before "ма" (май), or "март" would match "ма".
        val MONTH_STEMS = listOf(
            "янв" to 1, "фев" to 2, "мар" to 3, "апр" to 4, "ма" to 5, "июн" to 6,
            "июл" to 7, "авг" to 8, "сен" to 9, "окт" to 10, "ноя" to 11, "дек" to 12,
        )

        fun monthFromWord(word: String): Int? =
            MONTH_STEMS.firstOrNull { word.startsWith(it.first) }?.second

        fun dateOrNull(year: Int, month: Int, day: Int): LocalDate? =
            runCatching { LocalDate(year, month, day) }.getOrNull()

        fun LocalDate.plusDaysSafe(days: Int): LocalDate =
            LocalDate.fromEpochDays(this.toEpochDays() + days)
    }
}
