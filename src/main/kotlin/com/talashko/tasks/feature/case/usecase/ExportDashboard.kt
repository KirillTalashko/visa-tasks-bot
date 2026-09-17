package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.Client
import com.talashko.tasks.feature.case.model.ClientId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.ClientRepository
import com.talashko.tasks.feature.case.port.RowStyle
import com.talashko.tasks.feature.case.port.Spreadsheet
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

private val log = KotlinLogging.logger {}

/**
 * The "dashboard" tab: a small CRM overview in labelled blocks (feature-case.md,
 * the /client analytics). Read-only summary numbers over the whole database -
 * clients, recency distribution, cases, outcomes, money - so the operator sees
 * the state of the business at a glance and, above all, who to re-approach.
 *
 * Telegram-free and Sheets-free, like the other exports. Recency is computed by
 * the shared [RecencyRule], so the dashboard's "🔴 >года" count and the clients
 * tab's red rows are always the same clients.
 *
 * Layout note: the rows are a two-column label/value grid. Section titles are
 * [RowStyle.HEADER] (bold, shaded) to separate the blocks; the recency rows carry
 * their own tint to echo the clients tab. The very first row (grid row 0) is the
 * title - the port cannot style it, so it reads as plain text with a 📊 marker.
 */
class ExportDashboard(
    private val clients: ClientRepository,
    private val cases: CaseRepository,
    private val sheet: Spreadsheet,
    private val clock: Clock,
    private val zone: TimeZone,
) {
    private val recency = RecencyRule(zone)

    suspend operator fun invoke() {
        val now = clock.now().toLocalDateTime(zone)
        val today = now.date
        val allClients = clients.listAll()
        val allCases = cases.listAll()
        val casesByClient: Map<ClientId?, List<Case>> = allCases.groupBy { it.clientId }
        fun casesOf(c: Client): List<Case> = casesByClient[c.id] ?: emptyList()

        // --- client metrics ---
        val total = allClients.size
        val inWork = allClients.count { casesOf(it).any { case -> case.status == Case.Status.ACTIVE } }
        val noCases = allClients.count { casesOf(it).isEmpty() }
        val byBucket = allClients.groupingBy { recency.of(it, casesOf(it), today).bucket }.eachCount()
        fun bucket(b: RecencyBucket) = byBucket[b] ?: 0

        // --- case metrics (over every case, client-linked or legacy) ---
        val active = allCases.count { it.status == Case.Status.ACTIVE }
        val closed = allCases.count { it.status == Case.Status.CLOSED }
        val approved = allCases.count { it.outcome == Case.Outcome.APPROVED }
        val refused = allCases.count { it.outcome == Case.Outcome.REFUSED }
        val decided = approved + refused
        val conversion = if (decided > 0) "${approved * 100 / decided}%" else "—"
        val revenue = allCases.sumOf { it.cost }
        val paid = allCases.sumOf { it.paidAmount }

        val b = Blocks()
        b.title("📊 Дашборд · обновлено ${dateTime(now)}")

        b.section("КЛИЕНТЫ")
        b.metric("Всего клиентов", total)
        b.metric("В работе (есть активный кейс)", inWork)
        b.metric("Потенциальные — без кейсов", noCases)
        b.metric("Потенциальные — >года без обращения", bucket(RecencyBucket.STALE))

        b.section("ДАВНОСТЬ ОБЩЕНИЯ")
        b.metric("🟢 до 3 мес", bucket(RecencyBucket.FRESH), RowStyle.GREEN)
        b.metric("🟡 3–6 мес", bucket(RecencyBucket.WARM), RowStyle.YELLOW)
        b.metric("🟠 6–12 мес", bucket(RecencyBucket.COOL), RowStyle.ORANGE)
        b.metric("🔴 >года", bucket(RecencyBucket.STALE), RowStyle.RED)
        b.metric("нет данных", bucket(RecencyBucket.UNKNOWN))

        b.section("КЕЙСЫ")
        b.metric("Всего кейсов", allCases.size)
        b.metric("Активные", active)
        b.metric("Закрытые", closed)

        b.section("ИСХОДЫ")
        b.metric("Одобрено", approved)
        b.metric("Отказ", refused)
        b.text("Конверсия одобрения", conversion)

        b.section("ДЕНЬГИ")
        b.text("Выручка (Σ стоимости)", rubles(revenue))
        b.text("Оплачено (Σ)", rubles(paid))
        b.text("Остаток", rubles(revenue - paid))

        sheet.replace(TAB, b.rows, b.dataStyles())
        log.info { "refreshed the dashboard tab ($total client(s), ${allCases.size} case(s))" }
    }

    /**
     * Accumulates the two-column grid and a parallel style per row. The title is
     * grid row 0, which the port cannot style, so [dataStyles] drops its style and
     * returns exactly the styles for the data rows (rows 1..n).
     */
    private class Blocks {
        val rows = mutableListOf<List<String>>()
        private val styles = mutableListOf<RowStyle>()

        fun title(text: String) = add(text, "", RowStyle.HEADER)
        fun section(name: String) {
            add("", "", RowStyle.NONE) // a blank spacer above each block
            add(name, "", RowStyle.HEADER)
        }

        fun metric(label: String, value: Int, style: RowStyle = RowStyle.NONE) = add(label, value.toString(), style)
        fun text(label: String, value: String, style: RowStyle = RowStyle.NONE) = add(label, value, style)

        fun dataStyles(): List<RowStyle> = styles.drop(1) // row 0 (title) is unstyleable

        private fun add(label: String, value: String, style: RowStyle) {
            rows += listOf(label, value)
            styles += style
        }
    }

    private fun dateTime(t: kotlinx.datetime.LocalDateTime): String =
        "%04d-%02d-%02d %02d:%02d".format(t.year, t.month.number, t.day, t.hour, t.minute)

    private companion object {
        const val TAB = "Dashboard"
    }
}
