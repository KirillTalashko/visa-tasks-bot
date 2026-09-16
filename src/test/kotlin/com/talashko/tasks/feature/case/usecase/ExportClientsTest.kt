package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.FakeSpreadsheet
import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.port.RowColor
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days

/**
 * The clients export end to end against a fake sheet: real repositories, real
 * categorization, no Google. TEST_NOW is 2026-09-15 in São Paulo, so the recency
 * buckets are computed against a known "today".
 */
class ExportClientsTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val clients = SqliteClientRepository(fixture.database, clock)
    private val cases = SqliteCaseRepository(fixture.database, clock)
    private val sheet = FakeSpreadsheet()
    private val export = ExportClients(clients, cases, sheet, clock, zone)

    @AfterTest
    fun tearDown() = fixture.close()

    @Test
    fun `an empty database exports just the header on the clients tab`(): Unit = runBlocking {
        assertEquals(0, export())
        assertEquals(1, sheet.rowsOf(TAB).size, "only the header row")
        assertEquals("Код", sheet.rowsOf(TAB).single().first())
        assertContains(sheet.rowsOf(TAB).single(), "Категория")
    }

    @Test
    fun `last-contact recency drives the category label and the row color`(): Unit = runBlocking {
        // today = 2026-09-15. Created CL-0001..CL-0005, listed oldest-first.
        clients.create(ClientDraft(fullName = "Свежий", lastContactDate = "15.09.2026")) // 0 мес
        clients.create(ClientDraft(fullName = "Четыре", lastContactDate = "15.05.2026")) // 4 мес
        clients.create(ClientDraft(fullName = "Девять", lastContactDate = "15.12.2025")) // 9 мес
        clients.create(ClientDraft(fullName = "Год плюс", lastContactDate = "15.08.2025")) // 13 мес
        clients.create(ClientDraft(fullName = "Без даты")) // no date, no cases

        assertEquals(5, export())

        assertEquals(
            listOf(RowColor.GREEN, RowColor.YELLOW, RowColor.ORANGE, RowColor.RED, RowColor.NONE),
            sheet.colorsOf(TAB),
        )

        val rows = sheet.rowsOf(TAB)
        assertContains(rows[1][2], "🟢")
        assertContains(rows[2][2], "🟡")
        assertContains(rows[3][2], "🟠")
        assertContains(rows[4][2], "🔴")
        assertContains(rows[4][2], "предложить услуги")
        assertEquals("— нет данных", rows[5][2])
        // The resolved contact date is echoed as ISO; the no-data client shows none.
        assertEquals("2026-09-15", rows[1][3])
        assertEquals("0", rows[1][4], "0 days since a same-day contact")
        assertEquals("", rows[5][3])
    }

    @Test
    fun `month boundaries and the partial-month decrement map to the right buckets`(): Unit = runBlocking {
        // today = 2026-09-15. Created oldest-first; assert the whole color vector.
        clients.create(ClientDraft(fullName = "3мес ровно", lastContactDate = "15.06.2026")) // 3 -> 🟢 edge
        clients.create(ClientDraft(fullName = "4мес", lastContactDate = "15.05.2026")) // 4 -> 🟡
        clients.create(ClientDraft(fullName = "6мес ровно", lastContactDate = "15.03.2026")) // 6 -> 🟡 edge
        clients.create(ClientDraft(fullName = "7мес", lastContactDate = "15.02.2026")) // 7 -> 🟠
        clients.create(ClientDraft(fullName = "12мес ровно", lastContactDate = "15.09.2025")) // 12 -> 🟠 edge
        clients.create(ClientDraft(fullName = "13мес", lastContactDate = "15.08.2025")) // 13 -> 🔴
        // Day 16 > today's 15 -> the partial-month decrement fires: 4 months becomes 3.
        // Without the decrement this would be 🟡; with it, 🟢 - so this pins that branch.
        clients.create(ClientDraft(fullName = "недомесяц", lastContactDate = "16.05.2026")) // 3 -> 🟢

        export()
        assertEquals(
            listOf(
                RowColor.GREEN, RowColor.YELLOW, RowColor.YELLOW,
                RowColor.ORANGE, RowColor.ORANGE, RowColor.RED, RowColor.GREEN,
            ),
            sheet.colorsOf(TAB),
        )
    }

    @Test
    fun `an unparseable stored date is shown as-is and left uncategorized`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Неясный", lastContactDate = "не известно"))
        // The client HAS a case: proves we do NOT substitute the case date for free text.
        cases.create(CaseDraft(clientName = "Неясный", country = "UK", clientId = client.id))

        export()
        val row = sheet.rowsOf(TAB)[1]
        assertEquals("— нет данных", row[2], "free text cannot be categorized")
        assertEquals("не известно", row[3], "the raw value is shown, not the case date")
        assertEquals("", row[4], "no day count")
        assertEquals(RowColor.NONE, sheet.colorsOf(TAB).single())
    }

    @Test
    fun `with no stored date, the newest case's creation date stands in`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Кейсовый")) // last_contact blank
        cases.create(CaseDraft(clientName = "Кейсовый", country = "UK", clientId = client.id))

        export()
        val row = sheet.rowsOf(TAB)[1]
        // The case was created at TEST_NOW -> effective contact 2026-09-15, fresh.
        assertEquals("2026-09-15", row[3])
        assertContains(row[2], "🟢")
        assertEquals(RowColor.GREEN, sheet.colorsOf(TAB).single())
    }

    @Test
    fun `every client field lands in its own column`(): Unit = runBlocking {
        clients.create(
            ClientDraft(
                fullName = "Анна Иванова",
                telegram = "@anna",
                telegramId = "123",
                phone = "+7 900",
                email = "anna@mail.ru",
                citizenship = "РФ",
                residence = "Россия",
                birthDate = "15.04.1990",
                firstContactDate = "07.09.2026",
                lastContactDate = "15.09.2026",
                source = "Реклама",
                referredBy = "Пётр",
                familyId = "FAM-001",
                comment = "важный клиент",
            ),
        )

        export()
        // Columns 0..19, each value distinct so a transposition fails here.
        val row = sheet.rowsOf(TAB)[1]
        assertEquals("CL-0001", row[0])
        assertEquals("Анна Иванова", row[1])
        assertContains(row[2], "🟢")
        assertEquals("2026-09-15", row[3])
        assertEquals("0", row[4])
        assertEquals("0", row[5], "no cases yet")
        assertEquals("0 ₽", row[6])
        assertEquals("", row[7], "no cases -> no last country")
        assertEquals("РФ", row[8])
        assertEquals("Россия", row[9])
        assertEquals("+7 900", row[10])
        assertEquals("anna@mail.ru", row[11])
        assertEquals("@anna", row[12])
        assertEquals("123", row[13])
        assertEquals("15.04.1990", row[14])
        assertEquals("07.09.2026", row[15])
        assertEquals("Реклама", row[16])
        assertEquals("Пётр", row[17])
        assertEquals("FAM-001", row[18])
        assertEquals("важный клиент", row[19])
    }

    @Test
    fun `case aggregates count, sum revenue and show the latest country`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Мультикейс"))
        cases.create(CaseDraft(clientName = "Мультикейс", country = "UK", clientId = client.id, code = "UK-1", cost = 40000))
        clock.advance(1.days)
        cases.create(CaseDraft(clientName = "Мультикейс", country = "France", clientId = client.id, code = "FR-1", cost = 15000))

        export()
        val row = sheet.rowsOf(TAB)[1]
        assertEquals("2", row[5], "two cases")
        assertEquals("55 000 ₽", row[6], "40000 + 15000")
        assertEquals("France", row[7], "the newest case's country")
    }

    @Test
    fun `the export is a full overwrite, not an append`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Один"))

        assertEquals(1, export())
        assertEquals(2, sheet.rowsOf(TAB).size, "header + one client")

        assertEquals(1, export())
        assertEquals(2, sheet.rowsOf(TAB).size, "still header + one, not three")
        assertEquals(2, sheet.writes)
    }

    private companion object {
        const val TAB = "Клиенты"
    }
}
