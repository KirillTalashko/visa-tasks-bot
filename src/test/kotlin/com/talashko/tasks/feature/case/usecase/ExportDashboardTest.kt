package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.FakeSpreadsheet
import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.port.RowStyle
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * The dashboard tab end to end against a fake sheet. TEST_NOW is 2026-09-15 in
 * São Paulo, so the recency buckets and "today" are fixed.
 */
class ExportDashboardTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val clients = SqliteClientRepository(fixture.database, clock)
    private val cases = SqliteCaseRepository(fixture.database, clock)
    private val sheet = FakeSpreadsheet()
    private val export = ExportDashboard(clients, cases, sheet, clock, zone)

    @AfterTest
    fun tearDown() = fixture.close()

    /** The value cell of the metric row labelled [label]. */
    private fun value(label: String): String =
        sheet.rowsOf(TAB).first { it[0] == label }[1]

    /** The style of the row labelled [label] (row 0 is the unstyled title). */
    private fun styleOf(label: String): RowStyle {
        val idx = sheet.rowsOf(TAB).indexOfFirst { it[0] == label }
        return sheet.stylesOf(TAB)[idx - 1]
    }

    @Test
    fun `an empty database still renders the blocks, all zero`(): Unit = runBlocking {
        export()

        assertContains(sheet.rowsOf(TAB).first()[0], "Дашборд")
        assertContains(sheet.rowsOf(TAB).first()[0], "обновлено")
        assertEquals("0", value("Всего клиентов"))
        assertEquals("0", value("Всего кейсов"))
        assertEquals("—", value("Конверсия одобрения"), "no decided cases -> no percentage")
        assertEquals("0 ₽", value("Выручка (Σ стоимости)"))
        // The styles list is aligned to the data rows (every row except the title).
        assertEquals(sheet.rowsOf(TAB).size - 1, sheet.stylesOf(TAB).size)
    }

    @Test
    fun `the blocks count clients, cases, outcomes and money`(): Unit = runBlocking {
        // A: no cases, no date -> потенциальный без кейсов, bucket UNKNOWN.
        clients.create(ClientDraft(fullName = "А Безкейсов"))
        // B: an ACTIVE case, blank date -> в работе, bucket FRESH (case is today).
        val b = clients.create(ClientDraft(fullName = "Б Вработе"))
        cases.create(CaseDraft(clientName = "Б Вработе", country = "UK", clientId = b.id, cost = 40000, paidAmount = 10000))
        // C: >года contact, a closed APPROVED case -> bucket STALE.
        val c = clients.create(ClientDraft(fullName = "В Старый", lastContactDate = "15.08.2025"))
        val cCase = cases.create(CaseDraft(clientName = "В Старый", country = "FR", clientId = c.id, cost = 30000, paidAmount = 30000))
        cases.close(cCase.id, Case.Outcome.APPROVED)
        // D: 4-month contact, a closed REFUSED case -> bucket WARM.
        val d = clients.create(ClientDraft(fullName = "Г Отказ", lastContactDate = "15.05.2026"))
        val dCase = cases.create(CaseDraft(clientName = "Г Отказ", country = "DE", clientId = d.id, cost = 20000, paidAmount = 0))
        cases.close(dCase.id, Case.Outcome.REFUSED)

        export()

        // Clients block.
        assertEquals("4", value("Всего клиентов"))
        assertEquals("1", value("В работе (есть активный кейс)"))
        assertEquals("1", value("Потенциальные — без кейсов"))
        assertEquals("1", value("Потенциальные — >года без обращения"))
        // Recency distribution.
        assertEquals("1", value("🟢 до 3 мес"))
        assertEquals("1", value("🟡 3–6 мес"))
        assertEquals("0", value("🟠 6–12 мес"))
        assertEquals("1", value("🔴 >года"))
        assertEquals("1", value("нет данных"))
        // Cases block.
        assertEquals("3", value("Всего кейсов"))
        assertEquals("1", value("Активные"))
        assertEquals("2", value("Закрытые"))
        // Outcomes block.
        assertEquals("1", value("Одобрено"))
        assertEquals("1", value("Отказ"))
        assertEquals("50%", value("Конверсия одобрения"))
        // Money block.
        assertEquals("90 000 ₽", value("Выручка (Σ стоимости)"))
        assertEquals("40 000 ₽", value("Оплачено (Σ)"))
        assertEquals("50 000 ₽", value("Остаток"))
    }

    @Test
    fun `an overpaid remainder is formatted with a clean minus sign`(): Unit = runBlocking {
        // Paid more than the (zero) cost -> Остаток is negative. Digit count 6 is a
        // multiple of 3, the exact case where naive grouping strays the minus sign.
        val client = clients.create(ClientDraft(fullName = "Переплатил"))
        cases.create(CaseDraft(clientName = "Переплатил", country = "UK", clientId = client.id, cost = 0, paidAmount = 300000))

        export()
        assertEquals("-300 000 ₽", value("Остаток"), "the minus hugs the number, no stray space")
    }

    @Test
    fun `section titles are header-styled and recency rows keep their tint`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Кто-то", lastContactDate = "15.09.2026"))

        export()

        assertEquals(RowStyle.HEADER, styleOf("КЛИЕНТЫ"))
        assertEquals(RowStyle.HEADER, styleOf("ДЕНЬГИ"))
        assertEquals(RowStyle.GREEN, styleOf("🟢 до 3 мес"))
        assertEquals(RowStyle.RED, styleOf("🔴 >года"))
        assertEquals(RowStyle.NONE, styleOf("Всего клиентов"), "a plain metric row is unstyled")
    }

    private companion object {
        const val TAB = "dashboard"
    }
}
