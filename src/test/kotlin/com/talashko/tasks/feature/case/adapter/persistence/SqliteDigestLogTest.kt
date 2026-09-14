package com.talashko.tasks.feature.case.adapter.persistence

import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.platform.db.select
import com.talashko.tasks.platform.db.update
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

class SqliteDigestLogTest {

    private val fixture = TestDatabase()
    private val log = SqliteDigestLog(fixture.database)

    private val today = LocalDate(2026, 9, 15)
    private val tomorrow = LocalDate(2026, 9, 16)

    @AfterTest
    fun tearDown() = fixture.close()

    @Test
    fun `records a day once and reports it afterwards`(): Unit = runBlocking {
        assertFalse(log.wasSentOn(today), "nothing sent yet")

        assertTrue(log.recordSent(today, TEST_NOW, actionCount = 3))

        assertTrue(log.wasSentOn(today))
        assertFalse(log.wasSentOn(tomorrow), "only the recorded day counts")
    }

    @Test
    fun `a second record for the same day is refused and changes nothing`(): Unit = runBlocking {
        log.recordSent(today, TEST_NOW, actionCount = 3)

        // The restart-at-09:05 scenario: the job runs again and must not send
        // a second digest.
        assertFalse(log.recordSent(today, TEST_NOW + 5.hours, actionCount = 99))

        val stored = fixture.database.read { conn ->
            conn.select("SELECT sent_at, action_count FROM digest_log WHERE sent_on = ?", today.toString()) {
                it.getLong("sent_at") to it.getInt("action_count")
            }
        }
        assertEquals(listOf(TEST_NOW.epochSeconds to 3), stored, "the original row must survive untouched")
    }

    @Test
    fun `different days are independent`(): Unit = runBlocking {
        assertTrue(log.recordSent(today, TEST_NOW, actionCount = 1))
        assertTrue(log.recordSent(tomorrow, TEST_NOW + 24.hours, actionCount = 2))

        assertTrue(log.wasSentOn(today))
        assertTrue(log.wasSentOn(tomorrow))
    }

    @Test
    fun `the schema rejects a date that is not an ISO calendar day`(): Unit = runBlocking {
        // Guards the CHECK itself. It uses `IS` rather than `=`, because
        // date() yields NULL for unparseable input and a NULL CHECK passes -
        // with `=` this table accepted 'nonsense' and '15.09.2026'.
        for (bad in listOf("nonsense", "", "15.09.2026", "2026-9-5", "20260915", "2026-13-45")) {
            assertFailsWith<Exception>("'$bad' should not be storable") {
                fixture.database.transaction { conn ->
                    conn.update("INSERT INTO digest_log(sent_on, sent_at, action_count) VALUES (?, 1, 0)", bad)
                }
            }
        }

        fixture.database.transaction { conn ->
            conn.update("INSERT INTO digest_log(sent_on, sent_at, action_count) VALUES ('2026-09-15', 1, 0)")
        }
    }
}
