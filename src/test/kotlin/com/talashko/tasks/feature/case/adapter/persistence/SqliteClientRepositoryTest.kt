package com.talashko.tasks.feature.case.adapter.persistence

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.model.ClientId
import com.talashko.tasks.feature.case.port.ClientRepository
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class SqliteClientRepositoryTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val clients: ClientRepository = SqliteClientRepository(fixture.database, clock)

    @AfterTest
    fun tearDown() = fixture.close()

    @Test
    fun `creates a client with a generated CL code and reads back equal`(): Unit = runBlocking {
        val c = clients.create(
            ClientDraft(fullName = "Анна Иванова", telegram = "@anna", phone = "+7 900", familyId = "FAM-001"),
        )
        assertEquals(ClientId(1), c.id)
        assertEquals("CL-0001", c.code)
        assertEquals("Анна Иванова", c.fullName)
        assertEquals("@anna", c.telegram)
        assertEquals("FAM-001", c.familyId)
        assertEquals(c, clients.findById(c.id), "what create returns must equal what findById reads")

        // The code advances with the id - the uniqueness the schema relies on
        // (clients.code has no UNIQUE constraint; it is unique by construction).
        val second = clients.create(ClientDraft(fullName = "Борис Петров"))
        assertEquals("CL-0002", second.code)
    }

    @Test
    fun `setField updates a whitelisted column, moves the name index, refuses the rest`(): Unit = runBlocking {
        val c = clients.create(ClientDraft(fullName = "Анна Иванова", phone = "+7"))

        assertTrue(clients.setField(c.id, "phone", "+7 999"))
        assertEquals("+7 999", clients.findById(c.id)!!.phone)

        // full_name moves full_name_lc with it, and cannot be blanked.
        assertTrue(clients.setField(c.id, "full_name", "Анна Петрова"))
        assertTrue(clients.search("петрова").any { it.id == c.id }, "search follows the rename")
        assertFalse(clients.setField(c.id, "full_name", "   "), "name cannot be blanked")

        // Non-editable columns and injection attempts are refused (the whitelist).
        assertFalse(clients.setField(c.id, "code", "HACK"))
        assertFalse(clients.setField(c.id, "id = 1; DROP TABLE clients", "x"))
        assertEquals("Анна Петрова", clients.findById(c.id)!!.fullName, "refused writes changed nothing")
    }

    @Test
    fun `findByCode tolerates a missing hyphen, case and spaces`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Анна")) // -> CL-0001
        for (q in listOf("CL-0001", "cl0001", "CL0001", "cl-0001", " cl 0001 ")) {
            assertEquals("CL-0001", clients.findByCode(q)?.code, "«$q» should resolve to CL-0001")
        }
        assertNull(clients.findByCode("CL-0002"), "a different code finds nothing")
        assertNull(clients.findByCode(""), "empty finds nothing")
    }

    @Test
    fun `nextFamilyCode is one past the highest existing family number`(): Unit = runBlocking {
        assertEquals("FAM-0001", clients.nextFamilyCode(), "no families yet -> the first")

        clients.create(ClientDraft(fullName = "Иван", familyId = "FAM-0002"))
        clients.create(ClientDraft(fullName = "Пётр", familyId = "FAM-0009")) // a gap is fine
        clients.create(ClientDraft(fullName = "Ноль", familyId = "")) // no family -> ignored

        assertEquals("FAM-0010", clients.nextFamilyCode(), "one past the highest, gaps and all")
    }

    @Test
    fun `finds a client by its code`(): Unit = runBlocking {
        val c = clients.create(ClientDraft(fullName = "Пётр Петров"))
        assertEquals(c, clients.findByCode("CL-0001"))
        assertNull(clients.findByCode("CL-9999"))
    }

    @Test
    fun `search matches a Cyrillic substring of the name`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Анна Иванова"))
        clients.create(ClientDraft(fullName = "Пётр Иванов"))
        clients.create(ClientDraft(fullName = "Мария Сидорова"))

        assertEquals(setOf("Анна Иванова", "Пётр Иванов"), clients.search("иван").map { it.fullName }.toSet())
        assertEquals(listOf("Мария Сидорова"), clients.search("сидор").map { it.fullName })
        assertTrue(clients.search("   ").isEmpty(), "a blank query matches nothing")
    }

    @Test
    fun `search treats percent and underscore as literals`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Иван"))
        // Unescaped, "_" is a single-char wildcard and "%" matches anything.
        assertTrue(clients.search("_").isEmpty())
        assertTrue(clients.search("%").isEmpty())
    }

    @Test
    fun `setLastContactDate updates the field`(): Unit = runBlocking {
        val c = clients.create(ClientDraft(fullName = "Анна"))
        assertEquals("", c.lastContactDate)

        assertTrue(clients.setLastContactDate(c.id, "2026-09-15"))
        assertEquals("2026-09-15", clients.findById(c.id)!!.lastContactDate)

        assertFalse(clients.setLastContactDate(ClientId(999), "2026-01-01"), "no such client")
    }

    @Test
    fun `listAll returns clients oldest first`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Первый"))
        clock.advance(1.minutes)
        clients.create(ClientDraft(fullName = "Второй"))

        assertEquals(listOf("Первый", "Второй"), clients.listAll().map { it.fullName })
    }
}
