package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.FakeSpreadsheet
import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.DocumentDraft
import com.talashko.tasks.feature.case.port.CaseRepository
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * The backup export, exercised end to end against a fake sheet: real repository,
 * real row-building, no Google. TEST_NOW is 09:00 in São Paulo, so the ISO dates
 * are checkable.
 */
class ExportCasesTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val cases: CaseRepository = SqliteCaseRepository(fixture.database, clock)
    private val sheet = FakeSpreadsheet()
    private val export = ExportCases(cases, sheet, zone)

    @AfterTest
    fun tearDown() = fixture.close()

    @Test
    fun `an empty database exports just the header`(): Unit = runBlocking {
        assertEquals(0, export())
        assertEquals(1, sheet.rows.size, "only the header row")
        assertEquals("Код", sheet.rows.single().first())
        assertContains(sheet.rows.single(), "Клиент")
    }

    @Test
    fun `a case becomes one row with its fields, open actions and documents`(): Unit = runBlocking {
        cases.create(
            CaseDraft(
                clientName = "Иван Петров",
                country = "США",
                tripDates = "декабрь 2026",
                submissionDate = "не известно",
                paid = true,
                documents = listOf(DocumentDraft("паспорт", received = true), DocumentDraft("фото", received = false)),
                initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW)),
            ),
        )

        assertEquals(1, export())
        assertEquals(2, sheet.rows.size, "header + one case")

        // Columns: Код, Клиент, Статус, Оплата, Поездка, Подача, Этап,
        //          Открытые действия, Документы, Создан, Обновлён. (No Страна.)
        val row = sheet.rows[1]
        assertEquals("Иван Петров", row[1])
        assertEquals("активен", row[2])
        assertEquals("да", row[3])
        assertEquals("декабрь 2026", row[4])
        assertEquals("не известно", row[5])
        assertEquals("", row[6], "no stage set")
        assertContains(row[7], "заполнить лк")
        assertContains(row[7], "2026-09-15") // the reminder date, ISO in São Paulo
        // One document per LINE in the cell: the newline is the point, a "; " join
        // fails here. Missing docs sort first (ORDER BY received, name) - the
        // operator sees what is still to collect at the top of the cell.
        assertEquals("⬜ фото\n✅ паспорт", row[8])
        // The exact time pins the DISPLAY-zone conversion: TEST_NOW is 09:00 in
        // São Paulo but 12:00 in UTC, so a zone->UTC regression fails here.
        assertEquals("2026-09-15 09:00", row[9])
    }

    @Test
    fun `the code column shows the case code, or #id for a codeless case`(): Unit = runBlocking {
        cases.create(CaseDraft("Иван", "UK", code = "UK-0007", initialActions = listOf(ActionDraft("x", TEST_NOW))))
        val legacy = cases.create(CaseDraft("Анна", "Литва", initialActions = listOf(ActionDraft("y", TEST_NOW))))

        export()
        val byName = sheet.rows.drop(1).associateBy { it[1] }
        assertEquals("UK-0007", byName.getValue("Иван")[0], "the human-readable code, not the numeric id")
        assertEquals("#${legacy.id.value}", byName.getValue("Анна")[0], "a codeless case falls back to #id")
    }

    @Test
    fun `a closed case shows its outcome in the status column`(): Unit = runBlocking {
        val case = cases.create(
            CaseDraft("Анна", "Литва", initialActions = listOf(ActionDraft("подать", TEST_NOW))),
        )
        cases.close(case.id, Case.Outcome.APPROVED)

        export()
        assertEquals("закрыт: виза дали", sheet.rows[1][2]) // Статус column (Страна removed)
    }

    @Test
    fun `the export includes closed cases and is a full overwrite`(): Unit = runBlocking {
        cases.create(CaseDraft("Активный", "США", initialActions = listOf(ActionDraft("x", TEST_NOW))))
        val closed = cases.create(CaseDraft("Закрытый", "Литва", initialActions = listOf(ActionDraft("y", TEST_NOW))))
        cases.close(closed.id, Case.Outcome.REFUSED)

        assertEquals(2, export())
        assertEquals(3, sheet.rows.size, "header + both the active and the closed case")
        // The refused case is created second, so oldest-first it is row index 2.
        assertEquals("закрыт: отказ", sheet.rows[2][2]) // Статус column

        // A second run overwrites the sheet, it does not append.
        assertEquals(2, export())
        assertEquals(3, sheet.rows.size, "still header + two rows, not five")
        assertEquals(2, sheet.writes)
    }
}
