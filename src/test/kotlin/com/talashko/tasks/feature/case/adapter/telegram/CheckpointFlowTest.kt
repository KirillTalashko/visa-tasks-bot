package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.CaseModule
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.model.DocumentDraft
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteDigestLog
import com.talashko.tasks.feature.case.usecase.MorningDigest
import com.talashko.tasks.feature.case.usecase.TimedReminderDispatch
import com.talashko.tasks.FakeNotifier
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.ConversationRouter
import com.talashko.tasks.platform.conversation.adapter.SqliteConversationStore
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * The self-sustaining loop end to end: press [Готово], answer, and the case
 * grows its next action. Driven through the router exactly as the Telegram
 * gateway would, only the transport absent.
 */
class CheckpointFlowTest {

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

    /** A paid case with no missing documents, so the close-confirmation step is skipped. */
    private suspend fun aCase(): Pair<CaseId, Action> {
        val case = cases.create(
            CaseDraft(
                clientName = "Кирилл Талашко",
                country = "США",
                paid = true,
                initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW)),
            ),
        )
        return case.id to cases.card(case.id)!!.actions.single()
    }

    /** A second, distinct case - the morning digest hands out a button per reminder. */
    private suspend fun anotherCase(): Pair<CaseId, Action> {
        val case = cases.create(
            CaseDraft(
                clientName = "Анна Иванова",
                country = "Литва",
                paid = true,
                initialActions = listOf(ActionDraft("собрать справки", TEST_NOW)),
            ),
        )
        return case.id to cases.card(case.id)!!.actions.single()
    }

    /** The text of the case's one open action - what the checkpoint just created. */
    private suspend fun pendingTextOf(caseId: CaseId): String =
        cases.card(caseId)!!.actions.first { it.status == Action.Status.PENDING }.text

    // --- two open dialogs at once (the digest's eight buttons) ---------------

    @Test
    fun `every checkpoint prompt names its client, so a typed answer is never anonymous`() = runBlocking {
        val (_, first) = aCase()
        val (annaCase, second) = anotherCase()

        val q1 = router.onCallback(chat, "act:done:${first.id.value}")
        assertContains(q1.text, "Кирилл Талашко")

        // The second [Готово] takes over typing - the prompt says whose case it is.
        val q2 = router.onCallback(chat, "act:done:${second.id.value}")
        assertContains(q2.text, "Анна Иванова")

        val remind = router.onText(chat, "собрать документы")
        assertContains(remind.text, "Анна Иванова", message = "the remind step names the client too")

        val done = router.onText(chat, "+3")
        assertContains(done.text, "Анна Иванова", message = "and so does the confirmation")
        assertEquals("собрать документы", pendingTextOf(annaCase))
    }

    @Test
    fun `answering the older dialog by button hands typing back to it`() = runBlocking {
        // With one typing pointer per chat, the dialog the operator last TOUCHED
        // must own typed input - otherwise the newest prompt on screen belongs to a
        // dialog that typing cannot reach, and the answer lands on another client.
        val (kirillCase, first) = aCase()
        val (_, second) = anotherCase()

        router.onCallback(chat, "act:done:${first.id.value}")   // Кирилл: что дальше?
        router.onCallback(chat, "act:done:${second.id.value}")  // Анна: что дальше? (pointer -> Анна)

        // Tap the CLOSE button inside Кирилл's older dialog, then take it back:
        // both are flow answers addressed to that dialog, so it advances...
        router.onCallback(chat, "flow:act:${first.id.value}=__close__")
        val back = router.onCallback(chat, "flow:act:${first.id.value}=__back__")
        assertContains(back.text, "Кирилл Талашко")
        assertContains(back.text, "что дальше")

        // ...and typing now reaches Кирилл, the dialog just touched - not Анна.
        val remind = router.onText(chat, "донести паспорт")
        assertContains(remind.text, "Кирилл Талашко", message = "typing follows the last-touched dialog")

        router.onText(chat, "+3")
        assertEquals(
            "донести паспорт",
            pendingTextOf(kirillCase),
            "the typed action belongs to the case whose dialog was answered",
        )
    }

    @Test
    fun `pressing done closes the action and grows the next one`() = runBlocking {
        val (caseId, action) = aCase()

        val q1 = router.onCallback(chat, "act:done:${action.id.value}")
        assertContains(q1.text, "что дальше")
        // Deferred: the action stays PENDING until the dialog is finished, so an
        // abandoned checkpoint never strands the case.
        assertEquals(Action.Status.PENDING, cases.findAction(action.id)!!.status)

        val q2 = router.onText(chat, "записаться на подачу")
        assertContains(q2.text, "когда напомнить")
        // The remind buttons are addressed to this action's dialog.
        assertEquals("flow:act:${action.id.value}=+3", q2.keyboard.first().first().callbackData)

        val done = router.onCallback(chat, "flow:act:${action.id.value}=+7")
        assertContains(done.text, "записаться на подачу")

        // NOW the pressed action is done, and the successor exists.
        assertEquals(Action.Status.DONE, cases.findAction(action.id)!!.status)
        val next = cases.card(caseId)!!.actions.single { it.status == Action.Status.PENDING }
        assertEquals("записаться на подачу", next.text)
        // "+7" from today 2026-09-15 -> 2026-09-22, 09:00 São Paulo = 12:00Z.
        assertEquals(Instant.parse("2026-09-22T12:00:00Z"), next.remindAt)
        assertTrue(store.find(ConversationKey(chat, "act:${action.id.value}")) == null, "dialog cleared")
    }

    @Test
    fun `a checkpoint can schedule the next action at an explicit time`() = runBlocking {
        val (caseId, action) = aCase()
        router.onCallback(chat, "act:done:${action.id.value}")
        router.onText(chat, "позвонить в посольство")
        // A typed date with a time -> the next action is timed (individual delivery).
        val done = router.onText(chat, "20.09 11:15")
        assertContains(done.text, "11:15")

        val next = cases.card(caseId)!!.actions.single { it.status == Action.Status.PENDING }
        assertTrue(next.timed, "an explicit time makes the next action timed")
        assertEquals(Instant.parse("2026-09-20T14:15:00Z"), next.remindAt) // 11:15 São Paulo
    }

    @Test
    fun `finishing a case records the outcome and schedules the review reminder`() = runBlocking {
        val (caseId, action) = aCase()

        router.onCallback(chat, "act:done:${action.id.value}")
        // Press [Кейс завершён] instead of typing a next action.
        val outcomeQ = router.onCallback(chat, "flow:act:${action.id.value}=__close__")
        assertContains(outcomeQ.text, "результат по кейсу")

        val done = router.onCallback(chat, "flow:act:${action.id.value}=approved")
        assertContains(done.text, "виза дали")

        val card = cases.card(caseId)!!
        assertEquals(Case.Status.CLOSED, card.case.status)
        assertEquals(Case.Outcome.APPROVED, card.case.outcome)
        // The final "отзыв / фото визы" action is left PENDING on the closed case.
        val review = card.actions.single { it.status == Action.Status.PENDING }
        assertEquals("отзыв / фото визы", review.text)
        assertEquals(Instant.parse("2026-09-18T12:00:00Z"), review.remindAt) // +3 days at 09:00 SP
    }

    @Test
    fun `cancel at the outcome step rewinds to the checkpoint loop`() = runBlocking {
        val (caseId, action) = aCase()

        router.onCallback(chat, "act:done:${action.id.value}")
        router.onCallback(chat, "flow:act:${action.id.value}=__close__")
        val back = router.onCallback(chat, "flow:act:${action.id.value}=__back__")

        // Back to "что дальше?", the case still open (the mis-tap is undone).
        assertContains(back.text, "что дальше")
        assertEquals(Case.Status.ACTIVE, cases.card(caseId)!!.case.status)

        // The loop continues: a typed action grows the case instead of closing it.
        router.onText(chat, "позвонить в посольство")
        router.onText(chat, "+3")
        val pending = cases.card(caseId)!!.actions.filter { it.status == Action.Status.PENDING }
        assertEquals(listOf("позвонить в посольство"), pending.map { it.text })
        assertEquals(Case.Status.ACTIVE, cases.card(caseId)!!.case.status)
    }

    @Test
    fun `cancel at the close-confirm rewinds to the outcome choice`() = runBlocking {
        val case = cases.create(
            CaseDraft(
                clientName = "Олег Н.",
                country = "Литва",
                paid = false, // unpaid -> the close-confirmation appears
                initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW)),
            ),
        )
        val action = cases.card(case.id)!!.actions.single()

        router.onCallback(chat, "act:done:${action.id.value}")
        router.onCallback(chat, "flow:act:${action.id.value}=__close__")
        val confirm = router.onCallback(chat, "flow:act:${action.id.value}=approved")
        assertContains(confirm.text, "не оплачен")

        val back = router.onCallback(chat, "flow:act:${action.id.value}=__back__")
        assertContains(back.text, "результат по кейсу")
        assertEquals(Case.Status.ACTIVE, cases.card(case.id)!!.case.status, "still open after cancel")
    }

    @Test
    fun `re-picking the outcome after a cancel records the fresh choice`() = runBlocking {
        val case = cases.create(
            CaseDraft(
                clientName = "Олег Н.",
                country = "Литва",
                paid = false, // unpaid -> close-confirm shows, so we can cancel back from it
                initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW)),
            ),
        )
        val action = cases.card(case.id)!!.actions.single()

        router.onCallback(chat, "act:done:${action.id.value}")
        router.onCallback(chat, "flow:act:${action.id.value}=__close__")
        router.onCallback(chat, "flow:act:${action.id.value}=approved") // first: Дали -> close-confirm
        router.onCallback(chat, "flow:act:${action.id.value}=__back__") // cancel -> back to Результат
        router.onCallback(chat, "flow:act:${action.id.value}=refused") // fresh: Отказ -> close-confirm
        router.onCallback(chat, "flow:act:${action.id.value}=__close_asis__") // finalize

        val card = cases.card(case.id)!!
        assertEquals(Case.Status.CLOSED, card.case.status)
        assertEquals(Case.Outcome.REFUSED, card.case.outcome, "the fresh outcome wins, not the stale «approved»")
    }

    @Test
    fun `closing a client-linked case stamps the client last-contact date`() = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Мария Клиентова"))
        val case = cases.create(
            CaseDraft(
                clientName = client.fullName,
                country = "UK",
                clientId = client.id,
                paid = true, // paid + no pending docs -> no confirmation step
                initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW)),
            ),
        )
        val action = cases.card(case.id)!!.actions.single()

        router.onCallback(chat, "act:done:${action.id.value}")
        router.onCallback(chat, "flow:act:${action.id.value}=__close__")
        router.onCallback(chat, "flow:act:${action.id.value}=approved")

        // The close is the client's most recent contact - dated today, numeric.
        assertEquals(dates.todayNumeric(), clients.findById(client.id)!!.lastContactDate)
    }

    @Test
    fun `closing a case retires its other pending reminders`() = runBlocking {
        // An unpaid case carries two pending actions. Closing it must skip the
        // leftover ("уточнить оплату"), or findDue would nag about a closed case.
        val case = cases.create(
            CaseDraft(
                clientName = "Анна П.",
                country = "Испания",
                initialActions = listOf(
                    ActionDraft("заполнить лк", TEST_NOW),
                    ActionDraft("уточнить оплату", TEST_NOW + 2.days),
                ),
            ),
        )
        val first = cases.card(case.id)!!.actions.first { it.text == "заполнить лк" }

        router.onCallback(chat, "act:done:${first.id.value}")
        router.onCallback(chat, "flow:act:${first.id.value}=__close__")
        router.onCallback(chat, "flow:act:${first.id.value}=refused")
        // Unpaid -> the confirmation appears; "Закрыть как есть" finalizes without
        // creating a payment reminder.
        router.onCallback(chat, "flow:act:${first.id.value}=__close_asis__")

        val pending = cases.card(case.id)!!.actions.filter { it.status == Action.Status.PENDING }
        assertEquals(listOf("отзыв / фото визы"), pending.map { it.text }, "only the review action stays open")

        // Far in the future, findDue returns the review reminder but NOT the
        // skipped «уточнить оплату».
        val due = cases.findDue(TEST_NOW + 30.days).map { it.action.text }
        assertEquals(listOf("отзыв / фото визы"), due)
    }

    @Test
    fun `closing an unpaid case can keep a payment reminder alive`() = runBlocking {
        val case = cases.create(
            CaseDraft(
                clientName = "Олег Н.",
                country = "Литва",
                paid = false,
                initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW)),
            ),
        )
        val action = cases.card(case.id)!!.actions.single()

        router.onCallback(chat, "act:done:${action.id.value}")
        router.onCallback(chat, "flow:act:${action.id.value}=__close__")
        // Unpaid -> after the outcome, the confirmation appears with a pay-later option.
        val confirm = router.onCallback(chat, "flow:act:${action.id.value}=approved")
        assertContains(confirm.text, "не оплачен")
        assertEquals("flow:act:${action.id.value}=__pay_later__", confirm.keyboard.first().first().callbackData)

        val done = router.onCallback(chat, "flow:act:${action.id.value}=__pay_later__")
        assertContains(done.text, "оплат")

        val card = cases.card(case.id)!!
        assertEquals(Case.Status.CLOSED, card.case.status, "the case still closes")
        assertEquals(
            setOf("отзыв / фото визы", "получить оплату"),
            card.actions.filter { it.status == Action.Status.PENDING }.map { it.text }.toSet(),
            "a post-close payment reminder is kept alive alongside the review",
        )
        val payment = card.actions.single { it.text == "получить оплату" }
        assertEquals(Instant.parse("2026-09-22T12:00:00Z"), payment.remindAt) // +7 days at 09:00 SP
        assertTrue(!payment.timed, "the payment reminder rides the morning digest")
    }

    @Test
    fun `closing a case with unreceived documents warns and lists them`() = runBlocking {
        val case = cases.create(
            CaseDraft(
                clientName = "Мария С.",
                country = "Германия",
                paid = true, // paid, so the only warning is the documents
                documents = listOf(
                    DocumentDraft("справка из банка", received = false),
                    DocumentDraft("паспорт", received = true),
                ),
                initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW)),
            ),
        )
        val action = cases.card(case.id)!!.actions.single()

        router.onCallback(chat, "act:done:${action.id.value}")
        router.onCallback(chat, "flow:act:${action.id.value}=__close__")
        val confirm = router.onCallback(chat, "flow:act:${action.id.value}=approved")
        assertContains(confirm.text, "Не отмечены документы")
        assertContains(confirm.text, "справка из банка")
        // A paid case offers no payment option - the acknowledgement plus a cancel.
        assertEquals(
            listOf("flow:act:${action.id.value}=__close_asis__", "flow:act:${action.id.value}=__back__"),
            confirm.keyboard.single().map { it.callbackData },
        )

        router.onCallback(chat, "flow:act:${action.id.value}=__close_asis__")
        val card = cases.card(case.id)!!
        assertEquals(Case.Status.CLOSED, card.case.status)
        assertEquals(
            listOf("отзыв / фото визы"),
            card.actions.filter { it.status == Action.Status.PENDING }.map { it.text },
            "closing as-is creates no extra reminder",
        )
    }

    @Test
    fun `a second close dialog does not duplicate the payment reminder`() = runBlocking {
        // An unpaid case carries two pending actions, so two [Готово] taps can open
        // two independent checkpoint dialogs. Both closing with "Оплата потом" must
        // not create the payment reminder twice - only the dialog that actually
        // closed the case does.
        val case = cases.create(
            CaseDraft(
                clientName = "Двойной Клиент",
                country = "Литва",
                paid = false,
                initialActions = listOf(
                    ActionDraft("заполнить лк", TEST_NOW),
                    ActionDraft("уточнить оплату", TEST_NOW),
                ),
            ),
        )
        val actions = cases.card(case.id)!!.actions
        val a = actions.first { it.text == "заполнить лк" }
        val b = actions.first { it.text == "уточнить оплату" }

        // Both dialogs opened while the case is still ACTIVE + unpaid.
        router.onCallback(chat, "act:done:${a.id.value}")
        router.onCallback(chat, "act:done:${b.id.value}")

        // Dialog A closes with pay-later: case closes, payment #1 created.
        router.onCallback(chat, "flow:act:${a.id.value}=__close__")
        router.onCallback(chat, "flow:act:${a.id.value}=approved")
        val doneA = router.onCallback(chat, "flow:act:${a.id.value}=__pay_later__")
        assertContains(doneA.text, "оплат")

        // Dialog B is now a no-op close (case already CLOSED). It must add no second
        // payment reminder and must say so.
        router.onCallback(chat, "flow:act:${b.id.value}=__close__")
        router.onCallback(chat, "flow:act:${b.id.value}=approved")
        val doneB = router.onCallback(chat, "flow:act:${b.id.value}=__pay_later__")
        assertContains(doneB.text, "уже был закрыт")

        val payments = cases.card(case.id)!!.actions.filter { it.text == "получить оплату" }
        assertEquals(1, payments.size, "a second close must not duplicate the payment reminder")
    }

    @Test
    fun `a stale done button on an already-closed action is refused`() = runBlocking {
        val (_, action) = aCase()
        cases.completeAction(action.id, Action.Status.DONE, TEST_NOW)

        val reply = router.onCallback(chat, "act:done:${action.id.value}")
        assertContains(reply.text, "уже закрыто")
        assertNull(
            store.find(ConversationKey(chat, "act:${action.id.value}")),
            "no dialog should start for a stale button",
        )
    }

    @Test
    fun `done on the review reminder of a closed case acknowledges it without reopening the loop`() = runBlocking {
        // Close a case, which schedules the "отзыв / фото визы" action PENDING on
        // the CLOSED case; its reminder carries an act:done button.
        val (caseId, action) = aCase()
        router.onCallback(chat, "act:done:${action.id.value}")
        router.onCallback(chat, "flow:act:${action.id.value}=__close__")
        router.onCallback(chat, "flow:act:${action.id.value}=approved")
        val review = cases.card(caseId)!!.actions.single { it.status == Action.Status.PENDING }

        val reply = router.onCallback(chat, "act:done:${review.id.value}")

        assertContains(reply.text, "завершён")
        assertEquals(Action.Status.DONE, cases.findAction(review.id)!!.status, "review action is acknowledged")
        // No new action was grown on the closed case, and no dialog opened.
        assertTrue(cases.card(caseId)!!.actions.none { it.status == Action.Status.PENDING }, "loop terminated")
        assertNull(store.find(ConversationKey(chat, "act:${review.id.value}")))
    }

    @Test
    fun `an abandoned checkpoint leaves the action PENDING, not stranded`() = runBlocking {
        val (_, action) = aCase()

        router.onCallback(chat, "act:done:${action.id.value}") // opens the dialog, does not complete
        // Owner walks away; the dialog is later swept, or /cancel is pressed.
        router.onCommand(chat, "cancel", emptyList())

        assertEquals(
            Action.Status.PENDING,
            cases.findAction(action.id)!!.status,
            "an abandoned checkpoint must not leave the case with zero pending actions",
        )
    }

    @Test
    fun `snooze offers lengths then reschedules`() = runBlocking {
        val (_, action) = aCase()

        val options = router.onCallback(chat, "act:snooze:${action.id.value}")
        assertContains(options.text, "отложить")
        assertEquals(
            "flow:act:snooze:${action.id.value}=+7",
            options.keyboard.single()[1].callbackData,
        )

        val done = router.onCallback(chat, "flow:act:snooze:${action.id.value}=+7")
        assertContains(done.text, "Отложил")

        val rescheduled = cases.findAction(action.id)!!
        assertNull(rescheduled.notifiedAt, "reschedule must re-arm the reminder")
        assertEquals(Instant.parse("2026-09-22T12:00:00Z"), rescheduled.remindAt)
    }

    @Test
    fun `snooze accepts a TYPED date, not only its own buttons`() = runBlocking {
        // The reported bug: the digest's [Отложить] printed "на сколько отложить?"
        // from a STATELESS handler, so a typed answer carried no subject, found no
        // open dialog and died in "Не понимаю" - the bot asked a question it could
        // not hear the answer to, and the reminder could not be moved at all.
        val (_, action) = aCase()

        router.onCallback(chat, "act:snooze:${action.id.value}")
        val done = router.onText(chat, "завтра")

        assertContains(done.text, "Отложил")
        assertEquals(TEST_NOW + 1.days, cases.findAction(action.id)!!.remindAt)
    }

    @Test
    fun `snooze honors a typed time of day`() = runBlocking {
        val (_, action) = aCase()

        router.onCallback(chat, "act:snooze:${action.id.value}")
        val done = router.onText(chat, "20.09 15:30")

        assertContains(done.text, "20 сентября 2026 в 15:30")
        val stored = cases.findAction(action.id)!!
        // 15:30 Sao Paulo (UTC-3) = 18:30 UTC; timed -> delivered individually.
        assertEquals(Instant.parse("2026-09-20T18:30:00Z"), stored.remindAt)
        assertTrue(stored.timed)
    }

    @Test
    fun `a stale snooze button on a closed action aborts`() = runBlocking {
        val (_, action) = aCase()
        cases.completeAction(action.id, Action.Status.DONE, TEST_NOW)

        val reply = router.onCallback(chat, "act:snooze:${action.id.value}")
        assertContains(reply.text, "уже закрыто")
    }

    @Test
    fun `the case button renders the card`() = runBlocking {
        val (caseId, _) = aCase()

        val card = router.onCallback(chat, "case:open:${caseId.value}")
        assertContains(card.text, "Кирилл Талашко")
        assertContains(card.text, "заполнить лк")
    }

    @Test
    fun `the morning digest reminder closes the loop when its button is tapped`() = runBlocking {
        // The digest sends the reminder (marking it notified) with an act:done
        // button; tapping it turns the loop.
        val (caseId, action) = aCase()
        val notifier = FakeNotifier()
        val digest = MorningDigest(cases, SqliteDigestLog(fixture.database), notifier, clock, zone)
        assertTrue(digest(), "the digest should fire at 09:00 São Paulo (TEST_NOW)")
        // The digest carried the [Готово] button for this action.
        assertTrue(notifier.sent.single().keyboard.first().first().callbackData == "act:done:${action.id.value}")

        router.onCallback(chat, "act:done:${action.id.value}")
        router.onText(chat, "оплатить визовый сбор")
        router.onCallback(chat, "flow:act:${action.id.value}=+3")

        assertEquals(
            setOf("заполнить лк", "оплатить визовый сбор"),
            cases.card(caseId)!!.actions.map { it.text }.toSet(),
        )
    }
}
