package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.Client
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime

/**
 * How long since a client last had contact, bucketed. Shared by the clients tab
 * (which tints a row) and the dashboard (which counts clients per bucket), so the
 * two views can never disagree on what "🔴 >года" means.
 *
 * "Last contact" mirrors the card exactly: the stored last_contact_date when the
 * field is set (stamped dd.MM.yyyy on close), else the newest case's creation date
 * when the field is BLANK. A non-blank but unparseable value (free text like
 * «не известно») yields [RecencyBucket.UNKNOWN] and is shown verbatim - we do not
 * invent a recency from a case date the operator never meant as "last contact".
 */
enum class RecencyBucket(val label: String) {
    FRESH("🟢 до 3 мес"),
    WARM("🟡 3–6 мес"),
    COOL("🟠 6–12 мес"),
    STALE("🔴 >года — предложить услуги"),
    UNKNOWN("— нет данных"),
}

/** The verdict for one client: the bucket, the resolved date (null when unknown), the raw stored text. */
data class ClientRecency(val bucket: RecencyBucket, val effective: LocalDate?, val raw: String)

class RecencyRule(private val zone: TimeZone) {

    fun of(client: Client, clientCases: List<Case>, today: LocalDate): ClientRecency {
        val raw = client.lastContactDate.trim()
        val effective = if (raw.isNotEmpty()) {
            parseDate(raw)
        } else {
            clientCases.maxByOrNull { it.createdAt }?.createdAt?.toLocalDateTime(zone)?.date
        }
        if (effective == null) return ClientRecency(RecencyBucket.UNKNOWN, null, raw)

        val months = monthsBetween(effective, today)
        val bucket = when {
            months <= 3 -> RecencyBucket.FRESH
            months <= 6 -> RecencyBucket.WARM
            months <= 12 -> RecencyBucket.COOL
            else -> RecencyBucket.STALE
        }
        return ClientRecency(bucket, effective, raw)
    }

    private companion object {
        /** Full calendar months elapsed - the same "not yet a full month" rule a person uses. */
        fun monthsBetween(from: LocalDate, to: LocalDate): Int {
            var months = (to.year - from.year) * 12 + (to.month.number - from.month.number)
            if (to.day < from.day) months -= 1
            return months
        }

        /** Parses "dd.MM.yyyy" (the stamp format) or ISO "yyyy-MM-dd"; anything else -> null. */
        fun parseDate(text: String): LocalDate? {
            val t = text.trim()
            DMY.matchEntire(t)?.let { m ->
                return dateOrNull(m.groupValues[3].toInt(), m.groupValues[2].toInt(), m.groupValues[1].toInt())
            }
            ISO.matchEntire(t)?.let { m ->
                return dateOrNull(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            }
            return null
        }

        val DMY = Regex("""(\d{1,2})\.(\d{1,2})\.(\d{4})""")
        val ISO = Regex("""(\d{4})-(\d{1,2})-(\d{1,2})""")

        fun dateOrNull(year: Int, month: Int, day: Int): LocalDate? =
            runCatching { LocalDate(year, month, day) }.getOrNull()
    }
}
