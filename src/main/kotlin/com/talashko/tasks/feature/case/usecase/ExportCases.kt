package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseCard
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.Spreadsheet
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

private val log = KotlinLogging.logger {}

/**
 * Renders every case as a row and pushes the whole table to the [Spreadsheet] -
 * the one-way backup mirror (feature-case.md section 10.7). A full snapshot, not
 * an incremental sync: rebuilding the whole sheet each run cannot drift out of
 * step with the database, which is the entire point of a backup.
 *
 * Telegram-free and Sheets-free: it reads through the repository and writes
 * through the port, so it is exercised end to end against a fake in tests. Dates
 * are rendered as ISO in the display zone - sortable in a spreadsheet, and free
 * of the RussianDate formatter, which is a Telegram adapter this layer must not
 * import.
 */
class ExportCases(
    private val cases: CaseRepository,
    private val sheet: Spreadsheet,
    private val zone: TimeZone,
) {
    /** Returns the number of cases written (the header row is not counted). */
    suspend operator fun invoke(): Int {
        val cards = cases.listAll().mapNotNull { cases.card(it.id) }
        sheet.replace(TAB, listOf(HEADER) + cards.map(::row))
        log.info { "exported ${cards.size} case(s) to the sheet" }
        return cards.size
    }

    private fun row(card: CaseCard): List<String> {
        val c = card.case
        val open = card.actions
            .filter { it.status == Action.Status.PENDING }
            .joinToString("; ") { "${it.text} (${date(it.remindAt)})" }
        // One document per line inside the cell (the sheet renders "\n" as a line
        // break), so the operator scans the checklist vertically, not in a run-on row.
        val docs = card.documents.joinToString("\n") { "${if (it.received) "✅" else "⬜"} ${it.name}" }
        return listOf(
            // The human-readable code (UK-0264) is what the operator uses (/case,
            // the client card); the internal numeric id is shown nowhere. A legacy
            // codeless case falls back to "#<id>" so the column is never blank.
            c.code.ifBlank { "#${c.id.value}" },
            c.clientName,
            status(c),
            if (c.paid) "да" else "нет",
            c.tripDates,
            c.submissionDate,
            c.stage,
            open,
            docs,
            dateTime(c.createdAt),
            dateTime(c.updatedAt),
        )
    }

    private fun date(instant: Instant): String {
        val d = instant.toLocalDateTime(zone).date
        return "%04d-%02d-%02d".format(d.year, d.month.number, d.day)
    }

    private fun dateTime(instant: Instant): String {
        val t = instant.toLocalDateTime(zone)
        return "%04d-%02d-%02d %02d:%02d".format(t.year, t.month.number, t.day, t.hour, t.minute)
    }

    private companion object {
        const val TAB = "Cases"

        // No "Страна" column: the code already carries it (US-0001 -> США).
        val HEADER = listOf(
            "Код", "Клиент", "Статус", "Оплата", "Поездка",
            "Подача", "Этап", "Открытые действия", "Документы", "Создан", "Обновлён",
        )

        fun status(c: Case): String = when (c.status) {
            Case.Status.ACTIVE -> "активен"
            Case.Status.CLOSED -> when (c.outcome) {
                Case.Outcome.APPROVED -> "закрыт: виза дали"
                Case.Outcome.REFUSED -> "закрыт: отказ"
                null -> "закрыт"
            }
        }
    }
}
