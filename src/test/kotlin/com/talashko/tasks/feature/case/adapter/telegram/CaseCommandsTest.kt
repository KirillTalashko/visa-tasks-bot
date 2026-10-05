package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.markSent
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.ActionId
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.platform.Command
import com.talashko.tasks.platform.CommandContext
import com.talashko.tasks.platform.FeatureModule
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.ConversationRouter
import com.talashko.tasks.platform.conversation.adapter.SqliteConversationStore
import com.talashko.tasks.shared.OutgoingMessage
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * The navigation commands (feature-case.md §10.6), driven exactly as the router
 * drives them (name + args -> one [OutgoingMessage]) on a real database. The day
 * boundaries are the whole point of these tests: TEST_NOW is 09:00 in São Paulo,
 * so "today" and "this week" have a concrete, checkable edge.
 */
class CaseCommandsTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val cases: CaseRepository = SqliteCaseRepository(fixture.database, clock)
    private val dates = RussianDate(clock, zone)
    private val commands = CaseCommands(cases, dates, CaseView(dates), clock)

    // /case is a find-flow now, so it is driven through the router; the plain
    // navigation commands are still invoked directly.
    private val store = SqliteConversationStore(fixture.database)
    private val module = object : FeatureModule {
        override val commands: List<Command> = this@CaseCommandsTest.commands.commands()
        override val flows: List<ConversationFlow> = listOf(this@CaseCommandsTest.commands.findFlow())
    }
    private val router = ConversationRouter(listOf(module), store, clock)

    private val chat = 42L

    @AfterTest
    fun tearDown() = fixture.close()

    private suspend fun run(name: String, vararg args: String): OutgoingMessage =
        commands.commands().first { it.name == name }.handler(CommandContext(chat, args.toList()))

    private suspend fun newCase(name: String, country: String, remindAt: Instant, timed: Boolean = false): CaseId {
        val case = cases.create(
            CaseDraft(
                clientName = name,
                country = country,
                initialActions = listOf(ActionDraft("заполнить лк", remindAt, timed = timed)),
            ),
        )
        return case.id
    }

    private suspend fun actionOf(caseId: CaseId): ActionId = cases.card(caseId)!!.actions.single().id

    // --- /today -----------------------------------------------------------

    @Test
    fun `today lists overdue and today, but not the future`(): Unit = runBlocking {
        newCase("Пётр Просрочка", "США", TEST_NOW - 2.days)
        val todayId = actionOf(newCase("Иван Сегодня", "Канада", TEST_NOW))
        newCase("Анна Позже", "Литва", TEST_NOW + 3.days) // tomorrow+ -> out

        val reply = run("today")

        assertContains(reply.text, "На сегодня (2):")
        assertContains(reply.text, "Пётр Просрочка")
        assertContains(reply.text, "Иван Сегодня")
        assertFalse(reply.text.contains("Анна Позже"), "a reminder past today must not show in /today")

        // Every row can be closed or snoozed in place. Overdue sorts first.
        assertEquals(2, reply.keyboard.size)
        assertEquals("✅ Иван", reply.keyboard[1][0].label)
        assertEquals("act:done:${todayId.value}", reply.keyboard[1][0].callbackData)
        assertEquals("act:snooze:${todayId.value}", reply.keyboard[1][1].callbackData)
    }

    @Test
    fun `an already-notified reminder for today still appears in today`(): Unit = runBlocking {
        // /today is a schedule view, not an outbox: the morning digest having
        // already pinged it does not remove it from "what is on today".
        val id = actionOf(newCase("Кирилл Утро", "США", TEST_NOW))
        cases.markSent(cases.findAction(id)!!, TEST_NOW)

        val reply = run("today")
        assertContains(reply.text, "Кирилл Утро")
    }

    @Test
    fun `today excludes tomorrow morning - the exclusive end-of-today bound`(): Unit = runBlocking {
        // This pins the exact today/tomorrow edge, which the other /today tests
        // leave open: a reminder anchored at 09:00 tomorrow must NOT appear. It is
        // the one witness that fails if today() ever reaches past startOfDay(1)
        // (leaking tomorrow in) or short of it (hiding today's 09:00).
        newCase("Иван Сегодня", "Канада", TEST_NOW)         // today 09:00 -> in
        newCase("Анна Завтра", "Литва", TEST_NOW + 1.days)  // tomorrow 09:00 -> out

        val reply = run("today")
        assertContains(reply.text, "На сегодня (1):")
        assertContains(reply.text, "Иван Сегодня")
        assertFalse(
            reply.text.contains("Анна Завтра"),
            "the upper bound is the end of today: a reminder for tomorrow morning must not show in /today",
        )
    }

    @Test
    fun `a timed reminder in today shows its clock time, not (утром)`(): Unit = runBlocking {
        // 18:00 São Paulo today (TEST_NOW is 09:00 there). A timed reminder must
        // render its time via describe(), the one rendering path /today and /week
        // otherwise never exercise.
        newCase("Пётр Вечер", "США", TEST_NOW + 9.hours, timed = true)

        val reply = run("today")
        assertContains(reply.text, "Пётр Вечер")
        assertContains(reply.text, "в 18:00")
    }

    @Test
    fun `today shows a payment reminder with the got and snooze buttons`(): Unit = runBlocking {
        val caseId = cases.create(
            CaseDraft(
                clientName = "Иван Петров",
                country = "UK",
                initialActions = listOf(ActionDraft("уточнить оплату", TEST_NOW, isPayment = true)),
            ),
        ).id
        val actionId = actionOf(caseId)

        val reply = run("today")
        assertContains(reply.text, "уточнить оплату")
        // A payment reminder gets 💰 Получил / ⏰ Отложить, not the usual ✅/⏰.
        assertEquals(
            listOf("pay:got:${actionId.value}", "pay:snooze:${actionId.value}"),
            reply.keyboard.single().map { it.callbackData },
        )
        assertEquals("💰 Получил", reply.keyboard.single().first().label)
    }

    @Test
    fun `today is empty when nothing is due`(): Unit = runBlocking {
        newCase("Анна Позже", "Литва", TEST_NOW + 3.days)

        val reply = run("today")
        assertEquals("На сегодня напоминаний нет.", reply.text)
        assertTrue(reply.keyboard.isEmpty())
    }

    // --- /week ------------------------------------------------------------

    @Test
    fun `week lists today through the next six days, excluding overdue and day seven`(): Unit = runBlocking {
        newCase("Пётр Просрочка", "США", TEST_NOW - 2.days) // before today -> out of /week
        newCase("Иван Сегодня", "Канада", TEST_NOW)
        newCase("Мария Шестой", "Литва", TEST_NOW + 6.days)
        newCase("Далёкий Клиент", "Испания", TEST_NOW + 7.days) // day seven -> out

        val reply = run("week")

        assertContains(reply.text, "На неделю (2):")
        assertContains(reply.text, "Иван Сегодня")
        assertContains(reply.text, "Мария Шестой")
        assertFalse(reply.text.contains("Пётр Просрочка"), "/week looks forward, not at overdue")
        assertFalse(reply.text.contains("Далёкий Клиент"), "day seven is outside the week window")
    }

    // --- /stalled ---------------------------------------------------------

    @Test
    fun `stalled lists reminded-but-unacted active cases with their age`(): Unit = runBlocking {
        val stale = actionOf(newCase("Мария Застряла", "Германия", TEST_NOW - 10.days))
        cases.markSent(cases.findAction(stale)!!, TEST_NOW - 5.days) // reminded 5 days ago
        val fresh = actionOf(newCase("Олег Свежий", "США", TEST_NOW - 1.days))
        cases.markSent(cases.findAction(fresh)!!, TEST_NOW - 1.days) // reminded yesterday -> not stalled

        val reply = run("stalled")

        assertContains(reply.text, "⚠️ Без движения (1):")
        assertContains(reply.text, "Мария Застряла")
        assertContains(reply.text, "5 дн.")
        assertFalse(reply.text.contains("Олег Свежий"), "a fresh reminder is not stalled yet")
        val button = reply.keyboard.single().single()
        assertEquals("📁 Мария", button.label)
        assertContains(button.callbackData, "case:open:")
    }

    @Test
    fun `a closed case's pending review reminder never counts as stalled`(): Unit = runBlocking {
        val closedId = newCase("Тимур Закрыт", "Литва", TEST_NOW - 10.days)
        cases.closeWithFinalAction(closedId, Case.Outcome.APPROVED, ActionDraft("отзыв / фото визы", TEST_NOW - 8.days))
        // The review reminder is PENDING on purpose; age it past the threshold.
        val review = cases.card(closedId)!!.actions.first { it.status == Action.Status.PENDING }
        cases.markSent(review, TEST_NOW - 5.days)

        val reply = run("stalled")
        assertEquals("Всё в движении — застрявших кейсов нет.", reply.text)
        assertTrue(reply.keyboard.isEmpty())
    }

    // --- /case ------------------------------------------------------------

    @Test
    fun `case with one match renders the full card`(): Unit = runBlocking {
        newCase("Иван Петров", "США", TEST_NOW + 1.days)
        newCase("Анна Петрова", "Германия", TEST_NOW + 1.days)

        val reply = router.onCommand(chat, "case", listOf("Иван"))
        assertContains(reply.text, "📁 Иван Петров (США)")
        assertContains(reply.text, "заполнить лк") // the card lists its open action
        assertFalse(reply.text.contains("Анна Петрова"))

        // /case answers with the BUTTONED card: one [✏️][🕒] edit row for the open
        // action, same as case:open - reverting to the bare text must fail here.
        val row = reply.keyboard.single()
        assertTrue(row[0].callbackData.startsWith("act:text:"), "the edit-text button is on the card")
        assertTrue(row[1].callbackData.startsWith("act:time:"), "the edit-time button is on the card")
    }

    @Test
    fun `case finds by code, hyphen and case optional`(): Unit = runBlocking {
        cases.create(
            CaseDraft(
                clientName = "Иван Петров",
                country = "UK",
                code = "UK-0001",
                initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW + 1.days)),
            ),
        )

        // "uk0001" (no hyphen, lowercase) must still find "UK-0001".
        val reply = router.onCommand(chat, "case", listOf("uk0001"))
        assertContains(reply.text, "📁 Иван Петров (UK)")
    }

    @Test
    fun `case with several matches offers a pick-list`(): Unit = runBlocking {
        val ivan = newCase("Иван Петров", "США", TEST_NOW + 1.days)
        val anna = newCase("Анна Петрова", "Германия", TEST_NOW + 1.days)

        val reply = router.onCommand(chat, "case", listOf("Петров"))
        assertContains(reply.text, "Нашёл несколько")
        assertEquals(2, reply.keyboard.size)
        val targets = reply.keyboard.map { it.single().callbackData }.toSet()
        assertEquals(setOf("case:open:${ivan.value}", "case:open:${anna.value}"), targets)
    }

    @Test
    fun `case with no match says so`(): Unit = runBlocking {
        newCase("Иван Петров", "США", TEST_NOW + 1.days)

        val reply = router.onCommand(chat, "case", listOf("Хренов"))
        assertContains(reply.text, "Никого не нашёл")
        assertTrue(reply.keyboard.isEmpty())
    }

    @Test
    fun `bare case asks for a surname and then searches the typed reply`(): Unit = runBlocking {
        newCase("Иван Петров", "США", TEST_NOW + 1.days)

        val prompt = router.onCommand(chat, "case", emptyList())
        assertContains(prompt.text, "Кого ищем?")
        assertTrue(prompt.keyboard.isEmpty())

        // The typed surname reaches the search - it does NOT leak into another dialog.
        val card = router.onText(chat, "Иван")
        assertContains(card.text, "📁 Иван Петров (США)")
    }

    @Test
    fun `case caps a broad match and asks to narrow`(): Unit = runBlocking {
        repeat(11) { newCase("Клиент Номер$it", "США", TEST_NOW + 1.days) }

        val reply = router.onCommand(chat, "case", listOf("Клиент"))
        assertEquals(10, reply.keyboard.size, "the pick-list is capped so the keyboard stays sane")
        assertContains(reply.text, "первые 10 из 11")
    }

    // --- /list ------------------------------------------------------------

    @Test
    fun `list shows active cases each with an open button`(): Unit = runBlocking {
        val a = newCase("Иван Петров", "США", TEST_NOW + 1.days)
        newCase("Анна Сидорова", "Германия", TEST_NOW + 1.days)

        val reply = run("list")
        assertContains(reply.text, "Активные кейсы (2):")
        assertContains(reply.text, "Иван Петров (США)")
        assertEquals(2, reply.keyboard.size)
        assertContains(reply.keyboard.map { it.single().callbackData }, "case:open:${a.value}")
    }

    @Test
    fun `list is empty on a fresh database`(): Unit = runBlocking {
        val reply = run("list")
        assertContains(reply.text, "Активных кейсов нет")
        assertTrue(reply.keyboard.isEmpty())
    }
}
