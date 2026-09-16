package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.Client
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.ClientRepository
import com.talashko.tasks.feature.case.port.RowColor
import com.talashko.tasks.feature.case.port.Spreadsheet
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

private val log = KotlinLogging.logger {}

/**
 * Renders every client as a row on the "Клиенты" tab: all the data the intake
 * collects, the aggregates over their cases (count, revenue, last country), and a
 * recency category driven by how long since the last contact - the whole point of
 * this view (feature-case.md, the /client analytics). The category also tints the
 * whole row, so the clients gone quiet for over a year (🔴 "предложить услуги")
 * stand out.
 *
 * Telegram-free and Sheets-free: it reads through the repositories and writes
 * through the [Spreadsheet] port, so the categorization is tested end to end
 * against a fake. Dates render as ISO in the display zone - sortable and free of
 * the RussianDate formatter (a Telegram adapter this layer must not import).
 *
 * "Last contact" mirrors the card exactly: the stored last_contact_date when the
 * field is set (stamped dd.MM.yyyy on close), else the newest case's creation date.
 * A non-blank but unparseable value (free text like «не известно») is shown
 * as-is and left uncategorized - the card shows it verbatim too, and we will not
 * invent a recency from a case date the operator never meant as "last contact".
 */
class ExportClients(
    private val clients: ClientRepository,
    private val cases: CaseRepository,
    private val sheet: Spreadsheet,
    private val clock: Clock,
    private val zone: TimeZone,
) {
    /** Returns the number of clients written (the header row is not counted). */
    suspend operator fun invoke(): Int {
        val today = clock.now().toLocalDateTime(zone).date
        val all = clients.listAll() // CL-0001 first: the operator's chosen order (a stable, by-code list)

        val rows = mutableListOf<List<String>>()
        val colors = mutableListOf<RowColor>()
        for (client in all) {
            val clientCases = cases.casesOfClient(client.id)
            val recency = recency(client, clientCases, today)
            rows += row(client, clientCases, recency)
            colors += recency.color
        }

        sheet.replace(TAB, listOf(HEADER) + rows, colors)
        log.info { "exported ${all.size} client(s) to the sheet" }
        return all.size
    }

    private fun row(client: Client, clientCases: List<Case>, recency: Recency): List<String> {
        val latest = clientCases.maxByOrNull { it.createdAt }
        return listOf(
            client.code,
            client.fullName,
            recency.label,
            recency.lastContact,
            recency.daysSince,
            clientCases.size.toString(),
            money(clientCases.sumOf { it.cost }),
            latest?.country.orEmpty(),
            client.citizenship,
            client.residence,
            client.phone,
            client.email,
            client.telegram,
            client.telegramId,
            client.birthDate,
            client.firstContactDate,
            client.source,
            client.referredBy,
            client.familyId,
            client.comment,
        )
    }

    /** The recency verdict for one client: the label shown, the row tint, and the resolved date. */
    private data class Recency(val label: String, val color: RowColor, val lastContact: String, val daysSince: String)

    private fun recency(client: Client, clientCases: List<Case>, today: LocalDate): Recency {
        val raw = client.lastContactDate.trim()
        // Only a BLANK field falls back to the newest case's date (the card's rule).
        // A non-blank value is used exactly as entered; if it does not parse, it is
        // shown verbatim and left uncategorized rather than replaced by a case date.
        val effective = if (raw.isNotEmpty()) {
            parseDate(raw)
        } else {
            clientCases.maxByOrNull { it.createdAt }?.createdAt?.toLocalDateTime(zone)?.date
        }
        if (effective == null) {
            return Recency("— нет данных", RowColor.NONE, raw, "")
        }

        val months = monthsBetween(effective, today)
        val (label, color) = when {
            months <= 3 -> "🟢 до 3 мес" to RowColor.GREEN
            months <= 6 -> "🟡 3–6 мес" to RowColor.YELLOW
            months <= 12 -> "🟠 6–12 мес" to RowColor.ORANGE
            else -> "🔴 >года — предложить услуги" to RowColor.RED
        }
        val days = (today.toEpochDays() - effective.toEpochDays()).coerceAtLeast(0)
        return Recency(label, color, iso(effective), days.toString())
    }

    private fun iso(d: LocalDate): String = "%04d-%02d-%02d".format(d.year, d.month.number, d.day)

    private companion object {
        const val TAB = "Клиенты"

        val HEADER = listOf(
            "Код", "ФИО", "Категория", "Последнее обращение", "Дней без контакта",
            "Кейсов", "Выручка", "Последняя страна", "Гражданство", "Проживание",
            "Телефон", "Email", "Telegram", "Telegram ID", "Дата рождения",
            "Первое обращение", "Источник", "Кто рекомендовал", "Family ID", "Комментарий",
        )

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

        /** "40000" -> "40 000 ₽": manual grouping, so it does not depend on the JVM locale. */
        fun money(n: Int): String = "${n.toString().reversed().chunked(3).joinToString(" ").reversed()} ₽"
    }
}
