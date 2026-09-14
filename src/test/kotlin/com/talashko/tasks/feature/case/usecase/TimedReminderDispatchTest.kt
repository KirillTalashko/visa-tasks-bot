package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.FakeNotifier
import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.port.CaseRepository
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

class TimedReminderDispatchTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val cases: CaseRepository = SqliteCaseRepository(fixture.database, clock)
    private val notifier = FakeNotifier()
    private val dispatch = TimedReminderDispatch(cases, notifier, clock)

    @AfterTest
    fun tearDown() = fixture.close()

    private suspend fun addCase(name: String, remindAt: Instant, timed: Boolean) =
        cases.create(
            CaseDraft(
                clientName = name,
                country = "США",
                initialActions = listOf(ActionDraft("позвонить", remindAt, timed = timed)),
            ),
        ).id

    @Test
    fun `it delivers timed due reminders individually and leaves untimed ones for the digest`(): Unit = runBlocking {
        addCase("Тимур", remindAt = TEST_NOW - 1.hours, timed = true) // timed, due
        val untimedCase = addCase("Кирилл", remindAt = TEST_NOW - 1.days, timed = false) // untimed, due

        assertEquals(1, dispatch())
        assertEquals(1, notifier.sent.size)
        assertTrue(notifier.sent.single().text.contains("Тимур"))

        // The untimed reminder is untouched - it belongs to the morning digest.
        val untimed = cases.card(untimedCase)!!.actions.single()
        assertNull(untimed.notifiedAt, "an untimed reminder is not sent by the timed dispatch")
    }

    @Test
    fun `a timed reminder not yet due is not sent`(): Unit = runBlocking {
        addCase("Тимур", remindAt = TEST_NOW + 2.hours, timed = true)
        assertEquals(0, dispatch())

        clock.advance(3.hours)
        assertEquals(1, dispatch(), "sent once its time arrives")
    }

    @Test
    fun `delivery is idempotent`(): Unit = runBlocking {
        val id = addCase("Тимур", remindAt = TEST_NOW - 1.hours, timed = true)
        assertEquals(1, dispatch())
        assertEquals(0, dispatch(), "a delivered timed reminder is not sent again")
        assertNotNull(cases.card(id)!!.actions.single().notifiedAt)
    }
}
