package com.talashko.tasks.feature.case

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.adapter.telegram.CaseUnderClientFlow
import com.talashko.tasks.feature.case.adapter.telegram.ClientEdit
import com.talashko.tasks.feature.case.adapter.telegram.ClientView
import com.talashko.tasks.feature.case.adapter.telegram.RussianDate
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.ClientRepository
import com.talashko.tasks.platform.FeatureModule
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
import kotlin.time.Duration.Companion.minutes

class ClientModuleTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val clients: ClientRepository = SqliteClientRepository(fixture.database, clock)
    private val cases: CaseRepository = SqliteCaseRepository(fixture.database, clock)
    private val dates = RussianDate(clock, zone)
    private val view = ClientView(dates)
    private val store = SqliteConversationStore(fixture.database)
    private val modules: List<FeatureModule> =
        listOf(ClientModule(clients, cases, view, CaseUnderClientFlow(clients, cases, dates), ClientEdit(clients, cases, view)))
    private val router = ConversationRouter(modules, store, clock)

    private val chat = 42L

    @AfterTest
    fun tearDown() = fixture.close()

    @Test
    fun `bare client offers a create button`(): Unit = runBlocking {
        val reply = router.onCommand(chat, "client", emptyList())
        assertContains(reply.text, "Найти клиента")
        assertContains(reply.text, "CL-000N") // the prompt mentions searching by client number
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
    fun `client is found by code, hyphen and case optional`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Анна Смирнова")) // -> CL-0001
        // "cl0001" (no hyphen, lowercase) must still find "CL-0001".
        val reply = router.onCommand(chat, "client", listOf("cl0001"))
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
            "+7 900",        // phone
            "anna@mail.ru",  // email
            "РФ",            // citizenship
            "Россия",        // residence
            "15.04.1990",    // birth_date
            "07.09.2026",    // first_contact_date
            "-",             // last_contact_date (skip)
            "Рекомендация",  // source
            "Мария Петрова", // referred_by
            "FAM-1",         // family_id -> normalized to FAM-0001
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
        assertEquals("+7 900", c.phone)
        assertEquals("anna@mail.ru", c.email)
        assertEquals("РФ", c.citizenship)
        assertEquals("Россия", c.residence)
        assertEquals("15.04.1990", c.birthDate)
        assertEquals("07.09.2026", c.firstContactDate)
        assertEquals("Рекомендация", c.source)
        assertEquals("Мария Петрова", c.referredBy)
        assertEquals("FAM-0001", c.familyId, "a typed family code is normalized to FAM-NNNN")
        assertEquals("", c.lastContactDate, "«-» skips the field")
        assertEquals("", c.comment, "«-» skips the field")

        // The confirmation IS the client card, buttons included - a case can be
        // started right after the intake, as if /client <фамилия> had been typed.
        val buttons = done.keyboard.single()
        assertEquals("case:new:${c.id.value}", buttons[0].callbackData)
        assertEquals("client:edit:${c.id.value}", buttons[1].callbackData)
    }

    /** Drives a client intake up to the family question, skipping all steps in between. */
    private suspend fun intakeToFamily(fullName: String): OutgoingMessage {
        router.onCallback(chat, "client:new")
        router.onText(chat, fullName) // full_name
        var prompt = router.onText(chat, "-") // telegram
        repeat(9) { prompt = router.onText(chat, "-") } // phone … referred_by -> the family prompt
        return prompt
    }

    @Test
    fun `the family question suggests a namesake family and attaches to it`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Иван Петров", familyId = "FAM-0003"))

        val familyPrompt = intakeToFamily("Пётр Петров") // same surname
        assertContains(familyPrompt.text, "FAM-0003") // the namesake's family is suggested
        assertContains(familyPrompt.text, "Иван Петров") // with the member's name, so a coincidence is visible

        router.onText(chat, "FAM-0003") // attach
        router.onText(chat, "-") // comment
        router.onText(chat, "да") // confirm

        val petr = clients.listAll().first { it.fullName == "Пётр Петров" }
        assertEquals("FAM-0003", petr.familyId)
    }

    @Test
    fun `choosing a new family assigns the next FAM code`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Иван Петров", familyId = "FAM-0003"))

        intakeToFamily("Пётр Сидоров") // no namesake with a family
        router.onText(chat, "новая") // start a new family
        router.onText(chat, "-") // comment
        router.onText(chat, "да") // confirm

        val petr = clients.listAll().first { it.fullName == "Пётр Сидоров" }
        assertEquals("FAM-0004", petr.familyId, "one past the existing FAM-0003")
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
        // full_name + 12 more content steps (telegram … comment), all skipped.
        for (answer in listOf("Тест") + List(12) { "-" }) {
            router.onText(chat, answer)
        }
        val reply = router.onText(chat, "нет")
        assertContains(reply.text, "Отменено")
        assertTrue(clients.listAll().isEmpty(), "a declined intake must create no client")
    }

    // --- editing a client (the ✏️ Редактировать button) --------------------

    @Test
    fun `editing a client field from the card updates it and re-shows the menu`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Иван Петров", phone = "+7 900"))

        val menu = router.onCallback(chat, "client:edit:${client.id.value}")
        assertContains(menu.text, "✏️ Правка: Иван Петров")

        val prompt = router.onCallback(chat, "client:set:phone:${client.id.value}")
        assertContains(prompt.text, "Телефон")

        val done = router.onText(chat, "+7 999 000 11 22")
        assertContains(done.text, "Обновил")
        assertContains(done.text, "✏️ Правка") // the edit menu is shown again
        assertEquals("+7 999 000 11 22", clients.findById(client.id)!!.phone)
    }

    @Test
    fun `editing the full name also moves the search index`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Иван Петров"))
        router.onCallback(chat, "client:set:full_name:${client.id.value}")
        router.onText(chat, "Иван Сидоров")

        assertEquals("Иван Сидоров", clients.findById(client.id)!!.fullName)
        assertTrue(clients.search("сидоров").any { it.id == client.id }, "search follows the renamed client")
    }

    @Test
    fun `renaming a client propagates to the denormalized name on their cases`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Иван Петров"))
        cases.create(CaseDraft(clientName = client.fullName, country = "UK", clientId = client.id, code = "UK-0001"))

        router.onCallback(chat, "client:set:full_name:${client.id.value}")
        router.onText(chat, "Иван Сидоров")

        // The case shows the new name, and case search by the new surname finds it:
        // the search runs on the folded copy, so BOTH name columns must have moved.
        assertEquals("Иван Сидоров", cases.casesOfClient(client.id).single().clientName)
        assertTrue(cases.search("сидоров").any { it.clientId == client.id }, "case search follows the rename")
        assertTrue(cases.search("петров").none { it.clientId == client.id }, "the old surname no longer matches")
    }

    @Test
    fun `the full name cannot be cleared`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Иван Петров"))
        router.onCallback(chat, "client:set:full_name:${client.id.value}")
        val reply = router.onText(chat, "-") // a dash tries to clear it

        assertContains(reply.text, "нельзя оставить пустым")
        assertEquals("Иван Петров", clients.findById(client.id)!!.fullName, "name unchanged")
    }

    @Test
    fun `editing Family ID normalizes it the same way intake does`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Иван Петров"))

        router.onCallback(chat, "client:set:family_id:${client.id.value}")
        router.onText(chat, "FAM-3") // typed shorthand, as at intake

        assertEquals("FAM-0003", clients.findById(client.id)!!.familyId, "edit normalizes like intake, not stored raw")
    }

    @Test
    fun `editing Family ID to «новая» assigns the next free code`(): Unit = runBlocking {
        clients.create(ClientDraft(fullName = "Старший", familyId = "FAM-0005"))
        val client = clients.create(ClientDraft(fullName = "Новичок"))

        router.onCallback(chat, "client:set:family_id:${client.id.value}")
        router.onText(chat, "новая")

        assertEquals("FAM-0006", clients.findById(client.id)!!.familyId, "one past the highest existing")
    }

    @Test
    fun `a very long value is clipped in the reply so it stays sendable, but stored in full`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Болтун"))
        val huge = "ы".repeat(5000) // far over Telegram's 4096-char message limit

        router.onCallback(chat, "client:set:comment:${client.id.value}")
        val done = router.onText(chat, huge)

        assertEquals(huge, clients.findById(client.id)!!.comment, "the stored value is NOT truncated")
        assertTrue(done.text.length < 4096, "the reply is clipped to a sendable length")
        assertContains(done.text, "…", message = "a clip marker shows the value was shortened for display")
    }

    @Test
    fun `an absurdly long name does not make the edit menu unsendable`(): Unit = runBlocking {
        // The menu header echoes the name; without clipping it a 4000-char name
        // (intake has no length cap) would push the whole menu past 4096 and fail silently.
        val client = clients.create(ClientDraft(fullName = "Я".repeat(5000)))

        val menu = router.onCallback(chat, "client:edit:${client.id.value}")
        assertTrue(menu.text.length < 4096, "the header clips a huge name")
    }

    // --- case under a client (the [➕ Новый кейс] button) -------------------

    /** The ten text answers of a new-case questionnaire, before the "да" confirm. */
    private fun caseAnswers(country: String, cost: String, paid: String) = listOf(
        country,             // country code
        "Visitor",           // visa_type
        "декабрь 2026",      // trip_dates
        cost,                // cost
        paid,                // paid_amount
        "не известно",       // submission_date
        "загранпаспорт",     // docs_received
        "справка с работы",  // docs_missing
        "Заполнить анкету",  // next_action
        "+3",                // remind_at
    )

    @Test
    fun `a new case under a client gets a country-code id and links back`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Анна Иванова"))

        val start = router.onCallback(chat, "case:new:${client.id.value}")
        assertContains(start.text, "Код страны")

        for (answer in caseAnswers(country = "uk", cost = "40000", paid = "15000")) router.onText(chat, answer)
        val done = router.onText(chat, "да")

        assertContains(done.text, "UK-0001")
        // 40000 - 15000 outstanding -> a payment chase is added and announced.
        assertContains(done.text, "Остаток")

        val case = cases.casesOfClient(client.id).single()
        assertEquals("UK-0001", case.code)
        assertEquals("UK", case.country) // lowercased input is uppercased for the id
        assertEquals("Visitor", case.visaType)
        assertEquals("декабрь 2026", case.tripDates)
        assertEquals(40000, case.cost)
        assertEquals(15000, case.paidAmount)
        assertEquals(client.id, case.clientId)
        assertEquals("Анна Иванова", case.clientName, "name is denormalized from the client, not asked")
        assertFalse(case.paid, "an outstanding balance is not paid")

        // Two actions: the first action plus the "уточнить оплату" chase.
        val texts = cases.card(case.id)!!.actions.map { it.text }.toSet()
        assertEquals(setOf("Заполнить анкету", "уточнить оплату"), texts)
    }

    @Test
    fun `the new-case country step offers country buttons in rows`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Кнопочник"))

        val ask = router.onCallback(chat, "case:new:${client.id.value}")
        assertContains(ask.text, "Код страны")
        assertTrue(ask.keyboard.size > 1, "country buttons wrap into several rows")
        val uk = ask.keyboard.flatten().single { it.label.contains("Великобритания") }
        assertEquals("flow:case:new:${client.id.value}=UK", uk.callbackData)
    }

    @Test
    fun `picking a country button sets the case code from its abbreviation`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Выборщик"))
        router.onCallback(chat, "case:new:${client.id.value}")

        // Press the США button (value "US") instead of typing the code.
        router.onCallback(chat, "flow:case:new:${client.id.value}=US")
        // The rest of the questionnaire, minus the country answer.
        for (answer in caseAnswers(country = "US", cost = "0", paid = "0").drop(1)) router.onText(chat, answer)
        router.onText(chat, "да")

        val case = cases.casesOfClient(client.id).single()
        assertEquals("US", case.country)
        assertEquals("US-0001", case.code)
    }

    @Test
    fun `a fully paid new case is marked paid and chases nothing`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Пётр Петров"))
        router.onCallback(chat, "case:new:${client.id.value}")
        for (answer in caseAnswers(country = "FR", cost = "30000", paid = "30000")) router.onText(chat, answer)
        val done = router.onText(chat, "да")

        assertFalse(done.text.contains("Остаток"), "a covered balance announces no remainder")

        val case = cases.casesOfClient(client.id).single()
        assertTrue(case.paid)
        assertEquals(listOf("Заполнить анкету"), cases.card(case.id)!!.actions.map { it.text })
    }

    @Test
    fun `a new case with a skipped cost is untracked, not silently marked paid`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Без Цены"))
        router.onCallback(chat, "case:new:${client.id.value}")
        // cost "-" -> 0 (skipped), paid "-" -> 0: nothing tracked, nothing to chase.
        for (answer in caseAnswers(country = "DE", cost = "-", paid = "-")) router.onText(chat, answer)
        val done = router.onText(chat, "да")

        assertFalse(done.text.contains("Остаток"), "no balance to chase when cost is unset")

        val case = cases.casesOfClient(client.id).single()
        assertEquals(0, case.cost)
        assertFalse(case.paid, "a skipped cost must not read as fully paid")
        assertEquals(listOf("Заполнить анкету"), cases.card(case.id)!!.actions.map { it.text })
    }

    @Test
    fun `dashes in the case intake collapse to empty and no documents`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Минималист"))
        router.onCallback(chat, "case:new:${client.id.value}")
        // country + action + reminder are the only required answers; the rest are «-».
        val answers = listOf(
            "US",                 // country code
            "-",                  // visa_type
            "-",                  // trip_dates
            "-",                  // cost
            "-",                  // paid_amount
            "-",                  // submission_date
            "-",                  // docs_received
            "-",                  // docs_missing
            "Заполнить анкету",   // next_action
            "+3",                 // remind_at
        )
        for (a in answers) router.onText(chat, a)
        router.onText(chat, "да")

        val case = cases.casesOfClient(client.id).single()
        assertEquals("US", case.country)
        assertEquals("", case.visaType, "«-» collapses to empty")
        assertEquals("", case.tripDates)
        assertEquals("", case.submissionDate)
        assertEquals(0, case.cost)
        assertTrue(cases.card(case.id)!!.documents.isEmpty(), "«-» means no documents")
    }

    @Test
    fun `a morning reminder confirmed after 9 rolls to tomorrow instead of silently dying`(): Unit = runBlocking {
        // "+0" typed at 08:50 is valid (today 09:00 is still ahead), but the
        // operator confirms at 09:30 - after the digest. Saving the past morning
        // as-is would re-create the "never fires" reminder; it must roll forward.
        clock.instant = TEST_NOW - 10.minutes // 08:50 local
        val client = clients.create(ClientDraft(fullName = "Утренний Стык"))
        router.onCallback(chat, "case:new:${client.id.value}")
        for (answer in caseAnswers(country = "US", cost = "-", paid = "-").dropLast(1)) router.onText(chat, answer)
        router.onText(chat, "+0") // remind today at 09:00 - accepted at 08:50

        clock.instant = TEST_NOW + 30.minutes // 09:30 - today's digest has passed
        val done = router.onText(chat, "да")
        assertContains(done.text, "перенёс на завтра")

        val case = cases.casesOfClient(client.id).single()
        val action = cases.card(case.id)!!.actions.single()
        assertEquals(TEST_NOW + 1.days, action.remindAt, "rolled to tomorrow 09:00 - the next digest")
    }

    @Test
    fun `a new case for an unknown client aborts and creates nothing`(): Unit = runBlocking {
        val reply = router.onCallback(chat, "case:new:999")
        assertContains(reply.text, "устарела")
        assertTrue(cases.listAll().isEmpty(), "an orphan case must not be created")
    }

    @Test
    fun `the country code must be latin and money must be a number`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Тест Тестов"))
        router.onCallback(chat, "case:new:${client.id.value}")

        val badCode = router.onText(chat, "Великобритания")
        assertContains(badCode.text, "латиницей")

        router.onText(chat, "US")          // country ok
        router.onText(chat, "-")           // visa
        router.onText(chat, "-")           // trip
        val badMoney = router.onText(chat, "сорок тысяч") // cost step
        assertContains(badMoney.text, "сумма числом")

        assertTrue(cases.listAll().isEmpty(), "a case is created only after a valid confirm")
    }
}
