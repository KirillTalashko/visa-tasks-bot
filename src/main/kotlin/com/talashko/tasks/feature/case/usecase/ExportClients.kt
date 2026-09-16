package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.Client
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.ClientRepository
import com.talashko.tasks.feature.case.port.RowStyle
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
 * the RussianDate formatter (a Telegram adapter this layer must not import). The
 * recency rule itself lives in [RecencyRule], shared with the dashboard.
 */
class ExportClients(
    private val clients: ClientRepository,
    private val cases: CaseRepository,
    private val sheet: Spreadsheet,
    private val clock: Clock,
    private val zone: TimeZone,
) {
    private val recency = RecencyRule(zone)

    /** Returns the number of clients written (the header row is not counted). */
    suspend operator fun invoke(): Int {
        val today = clock.now().toLocalDateTime(zone).date
        val all = clients.listAll() // CL-0001 first: the operator's chosen order (a stable, by-code list)

        val rows = mutableListOf<List<String>>()
        val styles = mutableListOf<RowStyle>()
        for (client in all) {
            val clientCases = cases.casesOfClient(client.id)
            val verdict = recency.of(client, clientCases, today)
            rows += row(client, clientCases, verdict, today)
            styles += style(verdict.bucket)
        }

        sheet.replace(TAB, listOf(HEADER) + rows, styles)
        log.info { "exported ${all.size} client(s) to the sheet" }
        return all.size
    }

    private fun row(client: Client, clientCases: List<Case>, verdict: ClientRecency, today: LocalDate): List<String> {
        val latest = clientCases.maxByOrNull { it.createdAt }
        val lastContact = verdict.effective?.let(::iso) ?: verdict.raw
        val daysSince = verdict.effective
            ?.let { (today.toEpochDays() - it.toEpochDays()).coerceAtLeast(0).toString() }
            .orEmpty()
        return listOf(
            client.code,
            client.fullName,
            verdict.bucket.label,
            lastContact,
            daysSince,
            clientCases.size.toString(),
            rubles(clientCases.sumOf { it.cost }),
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

    private fun iso(d: LocalDate): String = "%04d-%02d-%02d".format(d.year, d.month.number, d.day)

    private companion object {
        const val TAB = "Клиенты"

        val HEADER = listOf(
            "Код", "ФИО", "Категория", "Последнее обращение", "Дней без контакта",
            "Кейсов", "Выручка", "Последняя страна", "Гражданство", "Проживание",
            "Телефон", "Email", "Telegram", "Telegram ID", "Дата рождения",
            "Первое обращение", "Источник", "Кто рекомендовал", "Family ID", "Комментарий",
        )

        fun style(bucket: RecencyBucket): RowStyle = when (bucket) {
            RecencyBucket.FRESH -> RowStyle.GREEN
            RecencyBucket.WARM -> RowStyle.YELLOW
            RecencyBucket.COOL -> RowStyle.ORANGE
            RecencyBucket.STALE -> RowStyle.RED
            RecencyBucket.UNKNOWN -> RowStyle.NONE
        }
    }
}
