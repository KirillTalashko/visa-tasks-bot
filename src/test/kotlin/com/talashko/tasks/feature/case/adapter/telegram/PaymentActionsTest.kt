package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.ActionId
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.platform.FeatureModule
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.ConversationRouter
import com.talashko.tasks.platform.conversation.adapter.SqliteConversationStore
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The 💰 Получил / ⏰ Отложить reactions to a payment reminder, driven through the
 * router as the gateway would. TEST_NOW is 2026-09-15 09:00 in São Paulo.
 */
class PaymentActionsTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val dates = RussianDate(clock, zone)
    private val cases: CaseRepository = SqliteCaseRepository(fixture.database, clock)
    private val store = SqliteConversationStore(fixture.database)
    private val payments = PaymentActions(cases, dates)
    private val module = object : FeatureModule {
        override val flows: List<ConversationFlow> = listOf(payments.gotFlow(), payments.snoozeFlow())
    }
    private val router = ConversationRouter(listOf(module), store, clock)
    private val chat = 42L

    @AfterTest
    fun tearDown() = fixture.close()

    private suspend fun paymentReminder(cost: Int, paid: Int): Pair<CaseId, ActionId> {
        val case = cases.create(
            CaseDraft(
                clientName = "Иван Петров",
                country = "UK",
                cost = cost,
                paidAmount = paid,
                initialActions = listOf(ActionDraft("уточнить оплату", TEST_NOW, isPayment = true)),
            ),
        )
        return case.id to cases.card(case.id)!!.actions.single().id
    }

    @Test
    fun `got records a partial payment and keeps the case unpaid`(): Unit = runBlocking {
        val (caseId, actionId) = paymentReminder(cost = 40000, paid = 10000)

        val ask = router.onCallback(chat, "pay:got:${actionId.value}")
        assertContains(ask.text, "Сколько получено")

        val done = router.onText(chat, "15000")
        assertContains(done.text, "остаток 15 000 ₽") // 40000 - (10000 + 15000)

        val case = cases.findById(caseId)!!
        assertEquals(25000, case.paidAmount)
        assertFalse(case.paid, "still short of the cost")
        assertEquals(Action.Status.DONE, cases.findAction(actionId)!!.status, "the reminder is closed")
    }

    @Test
    fun `got covering the cost marks the case paid`(): Unit = runBlocking {
        val (caseId, actionId) = paymentReminder(cost = 40000, paid = 10000)

        router.onCallback(chat, "pay:got:${actionId.value}")
        val done = router.onText(chat, "30000") // 10000 + 30000 = 40000
        assertContains(done.text, "оплачено полностью")

        val case = cases.findById(caseId)!!
        assertEquals(40000, case.paidAmount)
        assertTrue(case.paid)
    }

    @Test
    fun `got is idempotent - a second attempt records nothing more`(): Unit = runBlocking {
        val (caseId, actionId) = paymentReminder(cost = 40000, paid = 0)

        router.onCallback(chat, "pay:got:${actionId.value}")
        router.onText(chat, "40000")
        assertEquals(40000, cases.findById(caseId)!!.paidAmount)

        // The reminder is already DONE: opening it again is refused, no double count.
        val stale = router.onCallback(chat, "pay:got:${actionId.value}")
        assertContains(stale.text, "уже закрыто")
        assertEquals(40000, cases.findById(caseId)!!.paidAmount, "no second payment recorded")
    }

    @Test
    fun `snooze honors an explicit time of day - the only way back onto today after 9`(): Unit = runBlocking {
        val (_, actionId) = paymentReminder(cost = 40000, paid = 0)

        router.onCallback(chat, "pay:snooze:${actionId.value}")
        val reply = router.onText(chat, "20.09 15:30")
        assertContains(reply.text, "Отложил оплату → 20 сентября 2026 в 15:30")

        val stored = cases.findAction(actionId)!!
        // 15:30 São Paulo (UTC-3) = 18:30 UTC; timed -> the timed dispatch delivers it.
        assertEquals(Instant.parse("2026-09-20T18:30:00Z"), stored.remindAt)
        assertTrue(stored.timed)
    }

    @Test
    fun `snooze reschedules the payment reminder to a typed date`(): Unit = runBlocking {
        val (_, actionId) = paymentReminder(cost = 40000, paid = 0)

        val ask = router.onCallback(chat, "pay:snooze:${actionId.value}")
        assertContains(ask.text, "Когда напомнить")

        val done = router.onText(chat, "20.09")
        assertContains(done.text, "Отложил оплату")

        val action = cases.findAction(actionId)!!
        assertEquals(Action.Status.PENDING, action.status, "still open, just moved")
        assertEquals(Instant.parse("2026-09-20T12:00:00Z"), action.remindAt) // 09:00 São Paulo
        assertTrue(action.isPayment, "still a payment reminder after a reschedule")
    }
}
