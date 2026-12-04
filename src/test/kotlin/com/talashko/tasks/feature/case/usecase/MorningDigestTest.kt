package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.FakeNotifier
import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.markSent
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteDigestLog
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.ActionId
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.port.CaseRepository
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class MorningDigestTest {

    // TEST_NOW 2026-09-15T12:00Z is exactly 09:00 in São Paulo (UTC-3).
    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val cases: CaseRepository = SqliteCaseRepository(fixture.database, clock)
    private val digestLog = SqliteDigestLog(fixture.database)
    private val notifier = FakeNotifier()
    private val digest = MorningDigest(cases, digestLog, notifier, clock, zone)

    private val today = LocalDate(2026, 9, 15)

    @AfterTest
    fun tearDown() = fixture.close()

    private suspend fun newCase(name: String, country: String, remindAt: Instant): ActionId {
        val case = cases.create(
            CaseDraft(clientName = name, country = country, initialActions = listOf(ActionDraft("заполнить лк", remindAt))),
        )
        return cases.card(case.id)!!.actions.single().id
    }

    @Test
    fun `at 9am it delivers due reminders and marks them notified`(): Unit = runBlocking {
        val id = newCase("Кирилл Талашко", "США", TEST_NOW - 1.days)

        assertTrue(digest())

        val message = notifier.sent.single()
        assertContains(message.text, "Сегодня напоминаний: 1")
        assertContains(message.text, "Кирилл Талашко")
        // Buttons are labelled by the client's name, not a line number.
        assertEquals("✅ Кирилл", message.keyboard.first()[0].label)
        assertEquals("act:done:${id.value}", message.keyboard.first()[0].callbackData)
        assertEquals("⏰ Кирилл", message.keyboard.first()[1].label)
        assertEquals("act:snooze:${id.value}", message.keyboard.first()[1].callbackData)

        assertNotNull(cases.findAction(id)!!.notifiedAt, "a delivered reminder is recorded as sent")
        assertTrue(digestLog.wasSentOn(today))
    }

    @Test
    fun `a payment reminder in the digest gets the got and snooze buttons`(): Unit = runBlocking {
        // The digest is the real delivery path for payment reminders (untimed).
        val case = cases.create(
            CaseDraft(
                clientName = "Иван Петров",
                country = "UK",
                initialActions = listOf(ActionDraft("уточнить оплату", TEST_NOW - 1.days, isPayment = true)),
            ),
        )
        val id = cases.card(case.id)!!.actions.single().id

        assertTrue(digest())
        val message = notifier.sent.single()
        assertContains(message.text, "уточнить оплату")
        // 💰 Получил / ⏰ Отложить, not the usual ✅/⏰.
        assertEquals("💰 Получил", message.keyboard.first()[0].label)
        assertEquals("pay:got:${id.value}", message.keyboard.first()[0].callbackData)
        assertEquals("pay:snooze:${id.value}", message.keyboard.first()[1].callbackData)
    }

    @Test
    fun `it records the digest under the display-zone date, not the UTC date`(): Unit = runBlocking {
        // 23:30 in São Paulo is already the NEXT UTC day. The digest must key on
        // the local calendar day, or a late-evening send would be filed under
        // tomorrow and the morning digest would go out twice.
        clock.instant = Instant.parse("2026-09-16T02:30:00Z") // 2026-09-15 23:30 São Paulo

        assertTrue(digest())
        assertTrue(digestLog.wasSentOn(LocalDate(2026, 9, 15)), "filed under the São Paulo day")
        assertFalse(digestLog.wasSentOn(LocalDate(2026, 9, 16)), "not the UTC day")
    }

    @Test
    fun `it catches up when the first tick of the day lands after 9am`(): Unit = runBlocking {
        // The bot was down across 09:00 and starts at 10:00 São Paulo. The guard
        // is a date-based "not sent today", not a fire-at-exactly-09:00 window,
        // so it must still deliver - including reminders overdue from downtime.
        val id = newCase("Кирилл", "США", TEST_NOW - 1.days)
        clock.instant = Instant.parse("2026-09-15T13:00:00Z") // 10:00 São Paulo, nothing sent yet

        assertTrue(digest(), "a post-09:00 first tick still sends today's digest")
        assertTrue(digestLog.wasSentOn(today))
        assertNotNull(cases.findAction(id)!!.notifiedAt, "the overdue reminder is delivered, not skipped")
    }

    @Test
    fun `it does not fire before 9am`(): Unit = runBlocking {
        newCase("Кирилл", "США", TEST_NOW - 1.days)
        clock.instant = Instant.parse("2026-09-15T10:00:00Z") // 07:00 São Paulo

        assertFalse(digest())
        assertTrue(notifier.sent.isEmpty())
        assertFalse(digestLog.wasSentOn(today))
    }

    @Test
    fun `it fires at most once per day`(): Unit = runBlocking {
        newCase("Кирилл", "США", TEST_NOW - 1.days)

        assertTrue(digest())
        // A restart at 09:05 must not send a second digest.
        clock.advance(5.minutes)
        assertFalse(digest())
        assertEquals(1, notifier.sent.size)
    }

    @Test
    fun `the без движения block lists reminded-but-unacted cases`(): Unit = runBlocking {
        val stale = newCase("Мария К.", "Германия", TEST_NOW - 10.days)
        // Reminded 5 days ago, never acted on -> stalled (threshold 3 days).
        cases.markSent(cases.findAction(stale)!!, TEST_NOW - 5.days)

        assertTrue(digest())

        val message = notifier.sent.single()
        assertContains(message.text, "Без движения")
        assertContains(message.text, "Мария К.")
        assertContains(message.text, "5 дн.")
        // A stalled line offers the case card.
        assertEquals("case:open", message.keyboard.last().single().callbackData.substringBeforeLast(":"))
        // It is NOT in the "сегодня напоминаний" block (already notified).
        assertFalse(message.text.contains("Сегодня напоминаний"))
    }

    @Test
    fun `a stale timed reminder still appears in the без движения block`(): Unit = runBlocking {
        // The stalled block is timed-agnostic on purpose: a timed reminder that
        // was delivered and never acted on must still nag here, or it is exactly
        // the silently-stuck case the block exists to catch.
        val case = cases.create(
            CaseDraft(
                clientName = "Тимур",
                country = "Литва",
                initialActions = listOf(ActionDraft("позвонить в консульство", TEST_NOW - 10.days, timed = true)),
            ),
        )
        val action = cases.card(case.id)!!.actions.single()
        cases.markSent(action, TEST_NOW - 5.days) // delivered 5 days ago, no action since

        assertTrue(digest())
        val message = notifier.sent.single()
        assertContains(message.text, "Без движения")
        assertContains(message.text, "Тимур")
        assertEquals("case:open", message.keyboard.last().single().callbackData.substringBeforeLast(":"))
    }

    @Test
    fun `a timed reminder is excluded from the digest`(): Unit = runBlocking {
        newCase("Кирилл", "США", TEST_NOW - 1.days) // untimed -> digest
        cases.create(
            CaseDraft(
                clientName = "Тимур",
                country = "Литва",
                initialActions = listOf(ActionDraft("позвонить", TEST_NOW - 1.hours, timed = true)),
            ),
        )

        assertTrue(digest())
        val message = notifier.sent.single()
        assertContains(message.text, "Сегодня напоминаний: 1") // only the untimed one
        assertContains(message.text, "Кирилл")
        assertFalse(message.text.contains("Тимур"), "a timed reminder goes out separately, not in the digest")
    }

    @Test
    fun `an empty morning still sends a heartbeat`(): Unit = runBlocking {
        assertTrue(digest(), "even with nothing due, the daily 'жив' message goes out")
        assertContains(notifier.sent.single().text, "напоминаний нет")
        assertContains(notifier.sent.single().text, "Активных кейсов:")
        assertTrue(notifier.sent.single().keyboard.isEmpty())
    }

    @Test
    fun `an undelivered digest is not recorded and is retried`(): Unit = runBlocking {
        val id = newCase("Кирилл", "США", TEST_NOW - 1.days)

        notifier.deliver = false
        assertFalse(digest(), "an undelivered digest reports false")
        assertFalse(digestLog.wasSentOn(today), "and is not recorded, so it retries")
        assertNull(cases.findAction(id)!!.notifiedAt, "and does not mark reminders")

        notifier.deliver = true
        assertTrue(digest())
        assertNotNull(cases.findAction(id)!!.notifiedAt)
    }
}
