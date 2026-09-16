package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.FakeNotifier
import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.CaseModule
import com.talashko.tasks.feature.case.adapter.persistence.SqliteDigestLog
import com.talashko.tasks.feature.case.usecase.MorningDigest
import com.talashko.tasks.feature.case.usecase.TimedReminderDispatch
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.port.CaseRepository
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
import kotlin.time.Instant

/**
 * End-to-end intake: real database, real repository, driven through the router
 * exactly as the Telegram gateway would drive it - only the transport is absent.
 */
class IntakeFlowTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")

    private val cases: CaseRepository = SqliteCaseRepository(fixture.database, clock)
    private val clients = SqliteClientRepository(fixture.database, clock)
    private val store = SqliteConversationStore(fixture.database)
    private val dates = RussianDate(clock, zone)
    private val view = CaseView(dates)
    private val digest = MorningDigest(cases, SqliteDigestLog(fixture.database), FakeNotifier(), clock, zone)
    private val router = ConversationRouter(
        listOf(
            CaseModule(
                intake = IntakeFlow(cases, dates),
                checkpoint = CheckpointFlow(cases, clients, dates, clock),
                callbacks = CaseCallbacks(cases, dates, view),
                commands = CaseCommands(cases, dates, view, clock),
                edit = CaseEdit(cases, view),
                docs = CaseDocs(cases, view),
                digest = digest,
                timedDispatch = TimedReminderDispatch(cases, FakeNotifier(), clock),
                exporter = null,
                clientExporter = null,
            ),
        ),
        store,
        clock,
    )

    private val chat = 42L

    @AfterTest
    fun tearDown() = fixture.close()

    /** Feeds the standard answers; [paid] and [confirm] vary per test. */
    private suspend fun runIntake(paid: String = "да", confirm: String = "да"): String? {
        router.onCommand(chat, "new", emptyList())
        val answers = listOf(
            "Кирилл Талашко",       // client_name
            "США",                  // country
            "декабрь 2026",         // trip_dates
            paid,                   // paid
            "справка, паспорт",     // docs_received
            "справка о доходах",    // docs_missing
            "не известно",          // submission_date
            "заполнить лк",         // next_action
            "20.09",                // remind_at
        )
        for (a in answers) router.onText(chat, a)
        // The last prompt is the summary; confirm it.
        return router.onText(chat, confirm).text
    }

    @Test
    fun `a full questionnaire creates the case, its documents and its first action`() = runBlocking {
        val reply = runIntake()

        assertContains(reply!!, "Кейс создан")
        val case = cases.listActive().single()
        val card = cases.card(case.id)!!

        assertEquals("Кирилл Талашко", card.case.clientName)
        assertEquals("США", card.case.country)
        assertEquals("декабрь 2026", card.case.tripDates)
        assertTrue(card.case.paid)
        assertEquals("", card.case.stage, "stage is no longer collected at intake")
        assertEquals("не известно", card.case.submissionDate)

        assertEquals(
            mapOf("справка" to true, "паспорт" to true, "справка о доходах" to false),
            card.documents.associate { it.name to it.received },
        )

        val action = card.actions.single()
        assertEquals("заполнить лк", action.text)
        // "20.09" with today = 2026-09-15 -> 2026-09-20, 09:00 São Paulo = 12:00Z.
        assertEquals(Instant.parse("2026-09-20T12:00:00Z"), action.remindAt)

        assertTrue(store.find(ConversationKey(chat)) == null, "the dialog must be cleared after saving")
    }

    @Test
    fun `an unpaid case spawns a follow-up action`() = runBlocking {
        val reply = runIntake(paid = "нет")

        assertContains(reply!!, "уточнить оплату")
        val card = cases.card(cases.listActive().single().id)!!

        assertEquals(2, card.actions.size, "unpaid must add the «уточнить оплату» action")
        val texts = card.actions.map { it.text }.toSet()
        assertTrue("заполнить лк" in texts && "уточнить оплату" in texts)
    }

    @Test
    fun `declining the confirmation creates nothing`() = runBlocking {
        val reply = runIntake(confirm = "нет")

        assertContains(reply!!, "Отменено")
        assertTrue(cases.listActive().isEmpty(), "a declined intake must not create a case")
        assertNull(store.find(ConversationKey(chat)))
    }

    @Test
    fun `a bad date re-asks without losing progress`() = runBlocking {
        router.onCommand(chat, "new", emptyList())
        for (a in listOf("Кирилл", "США", "-", "да", "-", "-", "-", "заполнить лк")) {
            router.onText(chat, a)
        }

        val rejected = router.onText(chat, "когда-нибудь").text
        assertContains(rejected, "Не понял")
        val state = store.find(ConversationKey(chat))!!
        assertEquals("заполнить лк", state.answers["next_action"], "progress so far must be intact")

        // A good date now proceeds to the summary.
        val summary = router.onText(chat, "20.09").text
        assertContains(summary, "Напомнить: 20 сентября 2026")
    }

    @Test
    fun `an explicit time makes the first action timed`() = runBlocking {
        router.onCommand(chat, "new", emptyList())
        for (a in listOf("Пётр", "Канада", "-", "да", "-", "-", "-", "подать анкету")) {
            router.onText(chat, a)
        }
        // A reminder with a time -> individual delivery, not the digest.
        val summary = router.onText(chat, "20.09 16:45").text
        assertContains(summary, "16:45")
        router.onText(chat, "да")

        val action = cases.card(cases.listActive().single().id)!!.actions.single()
        assertTrue(action.timed, "an explicit time must mark the action timed")
        assertEquals(Instant.parse("2026-09-20T19:45:00Z"), action.remindAt) // 16:45 São Paulo
    }

    @Test
    fun `dashes collapse to empty and no documents`() = runBlocking {
        router.onCommand(chat, "new", emptyList())
        for (a in listOf("Анна", "Испания", "-", "нет", "-", "-", "-", "подать анкету", "+5")) {
            router.onText(chat, a)
        }
        router.onText(chat, "да")

        val card = cases.card(cases.listActive().single().id)!!
        assertEquals("", card.case.stage)
        assertEquals("", card.case.tripDates)
        assertTrue(card.documents.isEmpty(), "«-» means no documents")
    }
}
