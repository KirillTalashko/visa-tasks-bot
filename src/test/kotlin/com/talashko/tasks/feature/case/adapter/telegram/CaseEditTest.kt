package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.FakeNotifier
import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.CaseModule
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteDigestLog
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.CaseId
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * /edit end to end, driven through the router as the Telegram gateway would:
 * resolve a case, open its edit menu, change a field or flip the paid flag.
 */
class CaseEditTest {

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

    private suspend fun newCase(
        name: String,
        country: String = "США",
        paid: Boolean = false,
        submission: String = "",
        trip: String = "",
        stage: String = "",
    ): CaseId = cases.create(
        CaseDraft(
            clientName = name,
            country = country,
            paid = paid,
            submissionDate = submission,
            tripDates = trip,
            stage = stage,
            initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW)),
        ),
    ).id

    @Test
    fun `edit without a surname asks for one`(): Unit = runBlocking {
        val reply = router.onCommand(chat, "edit", emptyList())
        assertContains(reply.text, "Кого редактируем?")
        assertTrue(reply.keyboard.isEmpty())
    }

    @Test
    fun `edit with no match says so`(): Unit = runBlocking {
        newCase("Иван Петров")
        val reply = router.onCommand(chat, "edit", listOf("Хренов"))
        assertContains(reply.text, "Никого не нашёл")
    }

    @Test
    fun `edit with one match shows the edit menu`(): Unit = runBlocking {
        val id = newCase("Иван Петров", trip = "декабрь 2026")

        val menu = router.onCommand(chat, "edit", listOf("Иван"))
        assertContains(menu.text, "✏️ Иван Петров (США)")
        assertContains(menu.text, "Поездка: декабрь 2026")
        assertContains(menu.text, "Оплата: не оплачено")
        assertEquals("edit:set:trip:${id.value}", menu.keyboard[0][0].callbackData)
        assertEquals("edit:set:submission:${id.value}", menu.keyboard[0][1].callbackData)
        assertEquals("edit:set:stage:${id.value}", menu.keyboard[1][0].callbackData)
        assertEquals("edit:paid:${id.value}", menu.keyboard[2][0].callbackData)
    }

    @Test
    fun `edit with several matches offers a pick-list`(): Unit = runBlocking {
        val a = newCase("Иван Петров")
        val b = newCase("Анна Петрова", country = "Германия")

        val list = router.onCommand(chat, "edit", listOf("Петров"))
        assertContains(list.text, "Кого редактируем")
        assertEquals(
            setOf("edit:menu:${a.value}", "edit:menu:${b.value}"),
            list.keyboard.map { it.single().callbackData }.toSet(),
        )

        // Tapping a pick-list entry opens that case's edit menu.
        val menu = router.onCallback(chat, "edit:menu:${a.value}")
        assertContains(menu.text, "Иван Петров")
        assertContains(menu.text, "Оплата:")
    }

    @Test
    fun `editing the submission date saves it`(): Unit = runBlocking {
        val id = newCase("Иван Петров", submission = "не известно")

        router.onCommand(chat, "edit", listOf("Петров"))
        val prompt = router.onCallback(chat, "edit:set:submission:${id.value}")
        assertContains(prompt.text, "подача")

        val done = router.onText(chat, "20 сентября")
        assertContains(done.text, "Обновил")
        assertEquals("20 сентября", cases.findById(id)!!.submissionDate)
    }

    @Test
    fun `editing the trip dates saves them and leaves submission untouched`(): Unit = runBlocking {
        // Guards the hand-mirrored setTripDates against a wrong-column copy-paste:
        // if it wrote submission_date, the second assertion would catch it.
        val id = newCase("Иван Петров", trip = "декабрь 2026", submission = "не известно")

        router.onCommand(chat, "edit", listOf("Петров"))
        router.onCallback(chat, "edit:set:trip:${id.value}")
        val done = router.onText(chat, "ноябрь 2026")

        assertContains(done.text, "Обновил")
        val case = cases.findById(id)!!
        assertEquals("ноябрь 2026", case.tripDates)
        assertEquals("не известно", case.submissionDate, "editing trip must not touch submission")
    }

    @Test
    fun `editing the stage makes it show on the card`(): Unit = runBlocking {
        val id = newCase("Кирилл Талашко")

        // A fresh case has no stage, so the card hides the line entirely.
        val before = router.onCallback(chat, "case:open:${id.value}")
        assertFalse(before.text.contains("Этап"), "an empty stage is not shown")

        router.onCommand(chat, "edit", listOf("Кирилл"))
        router.onCallback(chat, "edit:set:stage:${id.value}")
        router.onText(chat, "подготовка к интервью")

        val after = router.onCallback(chat, "case:open:${id.value}")
        assertContains(after.text, "Этап: подготовка к интервью")
    }

    @Test
    fun `editing a field to a dash clears it`(): Unit = runBlocking {
        val id = newCase("Иван", submission = "20 сентября")

        router.onCommand(chat, "edit", listOf("Иван"))
        router.onCallback(chat, "edit:set:submission:${id.value}")
        router.onText(chat, "-")

        assertEquals("", cases.findById(id)!!.submissionDate, "«-» clears the field")
    }

    @Test
    fun `the paid button toggles the flag both ways`(): Unit = runBlocking {
        val id = newCase("Иван", paid = false)

        val menu = router.onCommand(chat, "edit", listOf("Иван"))
        assertContains(menu.text, "Оплата: не оплачено")

        val paid = router.onCallback(chat, "edit:paid:${id.value}")
        assertContains(paid.text, "Оплата: оплачено")
        assertTrue(cases.findById(id)!!.paid)

        val unpaid = router.onCallback(chat, "edit:paid:${id.value}")
        assertContains(unpaid.text, "Оплата: не оплачено")
        assertFalse(cases.findById(id)!!.paid)
    }
}
