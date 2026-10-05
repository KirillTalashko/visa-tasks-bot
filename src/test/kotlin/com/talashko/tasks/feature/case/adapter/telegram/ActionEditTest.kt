package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.FakeNotifier
import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.CaseModule
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteDigestLog
import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.usecase.MorningDigest
import com.talashko.tasks.feature.case.usecase.TimedReminderDispatch
import com.talashko.tasks.platform.conversation.ConversationRouter
import com.talashko.tasks.platform.conversation.adapter.SqliteConversationStore
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Editing a pending action from the case card, end to end: the [✏️ Действие] and
 * [🕒 Время] buttons each open a one-step dialog and change ONLY their own half -
 * the other survives untouched.
 */
class ActionEditTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val dates = RussianDate(clock, zone)
    private val cases: CaseRepository = SqliteCaseRepository(fixture.database, clock)
    private val clients = SqliteClientRepository(fixture.database, clock)
    private val view = CaseView(dates)
    private val store = SqliteConversationStore(fixture.database)
    private val router = ConversationRouter(
        listOf(
            CaseModule(
                checkpoint = CheckpointFlow(cases, clients, dates, clock),
                callbacks = CaseCallbacks(cases, dates, view),
                commands = CaseCommands(cases, dates, view, clock),
                edit = CaseEdit(cases, view),
                actionEdit = ActionEdit(cases, dates, view),
                docs = CaseDocs(cases, view),
                payments = PaymentActions(cases, dates),
                digest = MorningDigest(cases, SqliteDigestLog(fixture.database), FakeNotifier(), clock, zone),
                timedDispatch = TimedReminderDispatch(cases, FakeNotifier(), clock),
                sheetExport = null,
            ),
        ),
        store,
        clock,
    )

    private val chat = 42L

    @AfterTest
    fun tearDown() = fixture.close()

    /** One case with one pending action "заполнить лк"; returns (caseId, action). */
    private suspend fun aCase(): Pair<Long, Action> {
        val case = cases.create(
            CaseDraft(
                clientName = "Кирилл Талашко",
                country = "США",
                paid = true,
                initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW)),
            ),
        )
        return case.id.value to cases.card(case.id)!!.actions.single()
    }

    @Test
    fun `the case card carries an edit row for its open action`(): Unit = runBlocking {
        val (caseId, action) = aCase()

        val card = router.onCallback(chat, "case:open:$caseId")

        val row = card.keyboard.single()
        assertEquals("✏️ Действие", row[0].label)
        assertEquals("act:text:${action.id.value}", row[0].callbackData)
        assertEquals("🕒 Время", row[1].label)
        assertEquals("act:time:${action.id.value}", row[1].callbackData)
    }

    @Test
    fun `with two open actions the rows are labeled by the action text`(): Unit = runBlocking {
        val (caseId, _) = aCase()
        cases.addAction(com.talashko.tasks.feature.case.model.CaseId(caseId), ActionDraft("уточнить оплату", TEST_NOW, isPayment = true))

        val card = router.onCallback(chat, "case:open:$caseId")

        assertEquals(2, card.keyboard.size, "one edit row per open action")
        assertContains(card.keyboard[0][0].label, "заполнить лк")
        assertContains(card.keyboard[1][0].label, "уточнить оплат") // clipped to button size, "…" follows
    }

    @Test
    fun `editing the text keeps the reminder time`(): Unit = runBlocking {
        val (_, action) = aCase()

        val prompt = router.onCallback(chat, "act:text:${action.id.value}")
        assertContains(prompt.text, "заполнить лк") // the current text is shown

        val done = router.onText(chat, "дослать справку с работы")
        assertContains(done.text, "✅ Действие")
        assertContains(done.text, "📁 Кирилл Талашко") // the card is re-rendered
        assertTrue(done.keyboard.isNotEmpty(), "the re-rendered card keeps its edit buttons")

        val stored = cases.findAction(action.id)!!
        assertEquals("дослать справку с работы", stored.text)
        assertEquals(action.remindAt, stored.remindAt, "the time half is untouched")
    }

    @Test
    fun `editing the time keeps the text and honors an explicit clock time`(): Unit = runBlocking {
        val (_, action) = aCase()

        router.onCallback(chat, "act:time:${action.id.value}")
        val done = router.onText(chat, "20.09 15:30")
        assertContains(done.text, "напомню 20 сентября 2026 в 15:30")

        val stored = cases.findAction(action.id)!!
        // 15:30 São Paulo (UTC-3) = 18:30 UTC; timed, so it rides the timed dispatch.
        assertEquals(Instant.parse("2026-09-20T18:30:00Z"), stored.remindAt)
        assertTrue(stored.timed)
        assertEquals("заполнить лк", stored.text, "the text half is untouched")
    }

    @Test
    fun `a reminder in the past is rejected and the dialog asks again`(): Unit = runBlocking {
        // The clock stands at 09:00 local: an untimed "today" has already missed
        // this morning's digest and must be refused, not silently accepted.
        val (_, action) = aCase()

        router.onCallback(chat, "act:time:${action.id.value}")
        val rejected = router.onText(chat, "15.09")
        assertContains(rejected.text, "утро")

        val done = router.onText(chat, "+1") // tomorrow morning is fine
        assertContains(done.text, "напомню 16 сентября 2026 (утром)")
        assertEquals(TEST_NOW + 1.days, cases.findAction(action.id)!!.remindAt)
    }

    @Test
    fun `a stale edit button on a closed action aborts`(): Unit = runBlocking {
        val (_, action) = aCase()
        cases.completeAction(action.id, Action.Status.DONE, TEST_NOW)

        val reply = router.onCallback(chat, "act:text:${action.id.value}")
        assertContains(reply.text, "уже закрыто")

        assertEquals("заполнить лк", cases.findAction(action.id)!!.text, "nothing changed")
    }
}
