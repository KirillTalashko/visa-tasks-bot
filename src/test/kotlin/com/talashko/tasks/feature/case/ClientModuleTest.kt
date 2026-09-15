package com.talashko.tasks.feature.case

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.adapter.telegram.ClientView
import com.talashko.tasks.feature.case.adapter.telegram.RussianDate
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.ClientRepository
import com.talashko.tasks.platform.FeatureModule
import com.talashko.tasks.platform.conversation.ConversationRouter
import com.talashko.tasks.platform.conversation.adapter.SqliteConversationStore
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClientModuleTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val clients: ClientRepository = SqliteClientRepository(fixture.database, clock)
    private val cases: CaseRepository = SqliteCaseRepository(fixture.database, clock)
    private val view = ClientView(RussianDate(clock, zone))
    private val store = SqliteConversationStore(fixture.database)
    private val modules: List<FeatureModule> = listOf(ClientModule(clients, cases, view))
    private val router = ConversationRouter(modules, store, clock)

    private val chat = 42L

    @AfterTest
    fun tearDown() = fixture.close()

    @Test
    fun `bare client offers a create button`(): Unit = runBlocking {
        val reply = router.onCommand(chat, "client", emptyList())
        assertContains(reply.text, "Найти клиента")
        assertEquals("client:new", reply.keyboard.single().single().callbackData)
    }

    @Test
    fun `client with no match says so`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Иван Петров"))
        val reply = router.onCommand(chat, "client", listOf("Хренов"))
        assertContains(reply.text, "Никого не нашёл")
    }

    @Test
    fun `client with one match shows the card`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Иван Петров", telegram = "@ivan"))
        val reply = router.onCommand(chat, "client", listOf("Петров"))
        assertContains(reply.text, "📇 Иван Петров (CL-0001)")
        assertContains(reply.text, "@ivan")
    }

    @Test
    fun `client can be looked up by its code`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Анна Смирнова"))
        val reply = router.onCommand(chat, "client", listOf("CL-0001"))
        assertContains(reply.text, "📇 Анна Смирнова")
    }

    @Test
    fun `client with several matches offers a pick-list that opens a card`(): Unit = runBlocking {
        val a = clients.create(ClientDraft(fullName = "Иван Петров"))
        val b = clients.create(ClientDraft(fullName = "Анна Петрова"))

        val list = router.onCommand(chat, "client", listOf("Петров"))
        assertContains(list.text, "Нашёл несколько")
        assertEquals(
            setOf("client:open:${a.id.value}", "client:open:${b.id.value}"),
            list.keyboard.map { it.single().callbackData }.toSet(),
        )

        val card = router.onCallback(chat, "client:open:${a.id.value}")
        assertContains(card.text, "Иван Петров")
    }

    @Test
    fun `the intake creates a client from the questionnaire`(): Unit = runBlocking {
        val start = router.onCallback(chat, "client:new")
        assertContains(start.text, "Имя и фамилия")

        val answers = listOf(
            "Анна Иванова",  // full_name
            "@anna",         // telegram
            "123456789",     // telegram_id
            "+7 900",        // phone
            "anna@mail.ru",  // email
            "РФ",            // citizenship
            "Россия",        // residence
            "15.04.1990",    // birth_date
            "07.09.2026",    // first_contact_date
            "-",             // last_contact_date (skip)
            "Рекомендация",  // source
            "Мария Петрова", // referred_by
            "FAM-001",       // family_id
            "-",             // comment (skip)
        )
        for (answer in answers) router.onText(chat, answer)
        val done = router.onText(chat, "да") // confirm the summary

        assertContains(done.text, "Клиент заведён")
        assertContains(done.text, "CL-0001")

        // Every field pinned with a distinct value, so a transposition in the
        // draft mapping (e.g. phone<->email) fails here instead of shipping.
        val c = clients.listAll().single()
        assertEquals("Анна Иванова", c.fullName)
        assertEquals("@anna", c.telegram)
        assertEquals("123456789", c.telegramId)
        assertEquals("+7 900", c.phone)
        assertEquals("anna@mail.ru", c.email)
        assertEquals("РФ", c.citizenship)
        assertEquals("Россия", c.residence)
        assertEquals("15.04.1990", c.birthDate)
        assertEquals("07.09.2026", c.firstContactDate)
        assertEquals("Рекомендация", c.source)
        assertEquals("Мария Петрова", c.referredBy)
        assertEquals("FAM-001", c.familyId)
        assertEquals("", c.lastContactDate, "«-» skips the field")
        assertEquals("", c.comment, "«-» skips the field")
    }

    @Test
    fun `the pick-list caps at ten matches and notes the rest`(): Unit = runBlocking {
        repeat(11) { clients.create(ClientDraft(fullName = "Клиент Петров$it")) }

        val list = router.onCommand(chat, "client", listOf("Петров"))
        assertEquals(10, list.keyboard.size, "the pick-list is capped at ten")
        assertContains(list.text, "первые 10 из 11")
    }

    @Test
    fun `declining the intake confirmation creates nothing`(): Unit = runBlocking {
        router.onCallback(chat, "client:new")
        for (answer in listOf("Тест", "-", "-", "-", "-", "-", "-", "-", "-", "-", "-", "-", "-", "-")) {
            router.onText(chat, answer)
        }
        val reply = router.onText(chat, "нет")
        assertContains(reply.text, "Отменено")
        assertTrue(clients.listAll().isEmpty(), "a declined intake must create no client")
    }
}
