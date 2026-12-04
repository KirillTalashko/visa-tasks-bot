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
import com.talashko.tasks.feature.case.model.DocumentDraft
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
 * /docs end to end: resolve a case, tick documents off as they arrive, add ones
 * that surface later. Driven through the router as the Telegram gateway would.
 */
class CaseDocsTest {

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

    private suspend fun newCase(name: String, documents: List<Pair<String, Boolean>> = emptyList()): CaseId =
        cases.create(
            CaseDraft(
                clientName = name,
                country = "США",
                documents = documents.map { DocumentDraft(it.first, received = it.second) },
                initialActions = listOf(ActionDraft("заполнить лк", TEST_NOW)),
            ),
        ).id

    @Test
    fun `docs without a surname asks for one`(): Unit = runBlocking {
        val reply = router.onCommand(chat, "docs", emptyList())
        assertContains(reply.text, "Чьи документы?")
        assertTrue(reply.keyboard.isEmpty())
    }

    @Test
    fun `docs with no match says so`(): Unit = runBlocking {
        newCase("Иван Петров")
        val reply = router.onCommand(chat, "docs", listOf("Хренов"))
        assertContains(reply.text, "Никого не нашёл")
    }

    @Test
    fun `docs shows a toggle per document and an add button`(): Unit = runBlocking {
        val id = newCase("Иван Петров", listOf("паспорт" to true, "фото" to false))

        val menu = router.onCommand(chat, "docs", listOf("Петров"))
        assertContains(menu.text, "📄 Иван Петров (США) — документы")
        assertContains(menu.text, "✅ паспорт")
        assertContains(menu.text, "⬜ фото")
        assertEquals(3, menu.keyboard.size, "two document rows plus the add button")
        assertEquals("doc:add:${id.value}", menu.keyboard.last().single().callbackData)
    }

    @Test
    fun `an empty case shows a hint and just the add button`(): Unit = runBlocking {
        val id = newCase("Иван")

        val menu = router.onCommand(chat, "docs", listOf("Иван"))
        assertContains(menu.text, "Пока пусто")
        assertEquals(1, menu.keyboard.size)
        assertEquals("doc:add:${id.value}", menu.keyboard.single().single().callbackData)
    }

    @Test
    fun `toggling a document flips its received flag`(): Unit = runBlocking {
        val id = newCase("Иван", listOf("анкета" to false))

        val menu = router.onCommand(chat, "docs", listOf("Иван"))
        val button = menu.keyboard.flatten().single { it.label.contains("анкета") }
        assertEquals("doc:toggle:${id.value}:${documentToken("анкета")}", button.callbackData)
        assertContains(button.label, "⬜ анкета")

        val ticked = router.onCallback(chat, button.callbackData)
        assertTrue(cases.documentsOf(id).single().received)
        assertContains(ticked.keyboard.flatten().single { it.label.contains("анкета") }.label, "✅ анкета")

        // Toggling the same button again un-ticks it.
        router.onCallback(chat, button.callbackData)
        assertFalse(cases.documentsOf(id).single().received)
    }

    @Test
    fun `a document button still toggles its own document after another is added`(): Unit = runBlocking {
        // The regression this guards: with positional indexing, adding a document
        // that sorts earlier shifted every later index, so a tap on a scrolled-up
        // (stale) menu silently toggled the WRONG document. A stable token fixes it.
        val id = newCase("Иван", listOf("Паспорт" to false, "Фото" to false))

        val menu = router.onCommand(chat, "docs", listOf("Иван"))
        val pasport = menu.keyboard.flatten().single { it.label.contains("Паспорт") }

        // Add "Бронь" - it sorts before "Паспорт" and would shift a name index.
        router.onCallback(chat, "doc:add:${id.value}")
        router.onText(chat, "Бронь")

        // Tapping the ORIGINAL Паспорт button must still toggle Паспорт.
        router.onCallback(chat, pasport.callbackData)
        assertTrue(cases.documentsOf(id).single { it.name == "Паспорт" }.received, "the stale button toggled its own document")
        assertFalse(cases.documentsOf(id).single { it.name == "Бронь" }.received, "not the newly added one")
    }

    @Test
    fun `adding a document puts it on the checklist unreceived`(): Unit = runBlocking {
        val id = newCase("Иван")

        router.onCallback(chat, "doc:add:${id.value}")
        val done = router.onText(chat, "справка из банка")
        assertContains(done.text, "Добавил документ")

        val documents = cases.documentsOf(id)
        assertEquals("справка из банка", documents.single().name)
        assertFalse(documents.single().received, "a freshly added document starts unreceived")
    }

    @Test
    fun `adding a document that already exists does not un-tick it`(): Unit = runBlocking {
        val id = newCase("Иван", listOf("паспорт" to true))

        router.onCallback(chat, "doc:add:${id.value}")
        val done = router.onText(chat, "паспорт")
        assertContains(done.text, "уже в списке")

        val documents = cases.documentsOf(id)
        assertEquals(1, documents.size, "no duplicate row")
        assertTrue(documents.single().received, "the existing received flag survives")
    }

    @Test
    fun `adding a blank name is rejected`(): Unit = runBlocking {
        val id = newCase("Иван")

        router.onCallback(chat, "doc:add:${id.value}")
        val rejected = router.onText(chat, "   ")
        assertContains(rejected.text, "Нужно название")
        assertTrue(cases.documentsOf(id).isEmpty(), "nothing added on a blank name")
    }

    @Test
    fun `docs with several matches offers a pick-list`(): Unit = runBlocking {
        val a = newCase("Иван Петров")
        val b = newCase("Анна Петрова")

        val list = router.onCommand(chat, "docs", listOf("Петров"))
        assertContains(list.text, "Чьи документы")
        assertEquals(
            setOf("doc:menu:${a.value}", "doc:menu:${b.value}"),
            list.keyboard.map { it.single().callbackData }.toSet(),
        )

        val menu = router.onCallback(chat, "doc:menu:${a.value}")
        assertContains(menu.text, "Иван Петров")
    }
}
