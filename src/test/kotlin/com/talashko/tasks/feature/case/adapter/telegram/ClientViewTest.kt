package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.model.ClientId
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.days

class ClientViewTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val zone = TimeZone.of("America/Sao_Paulo")
    private val clients = SqliteClientRepository(fixture.database, clock)
    private val cases = SqliteCaseRepository(fixture.database, clock)
    private val view = ClientView(RussianDate(clock, zone))

    @AfterTest
    fun tearDown() = fixture.close()

    private suspend fun addCase(clientId: ClientId, code: String, country: String, visa: String, cost: Int, stage: String = "") =
        cases.create(
            CaseDraft(
                clientName = "Анна Иванова",
                country = country,
                clientId = clientId,
                code = code,
                visaType = visa,
                cost = cost,
                stage = stage,
            ),
        )

    @Test
    fun `card shows data, case history and computed aggregates`(): Unit = runBlocking {
        val client = clients.create(
            ClientDraft(fullName = "Анна Иванова", telegram = "@anna", phone = "+7 900", familyId = "FAM-001"),
        )
        addCase(client.id, "UK-0264", "UK", "Visitor", 40000, stage = "сбор документов")
        clock.advance(1.days)
        val fr = addCase(client.id, "FR-0181", "France", "Schengen", 20000)
        cases.close(fr.id, Case.Outcome.APPROVED)
        clock.advance(1.days)
        val usa = addCase(client.id, "USA-0092", "USA", "B1/B2", 35000)
        cases.close(usa.id, Case.Outcome.APPROVED)

        val card = view.cardText(client, cases.casesOfClient(client.id))

        assertContains(card, "📇 Анна Иванова (CL-0001)")
        assertContains(card, "Telegram: @anna")
        assertContains(card, "Family ID: FAM-001")

        assertContains(card, "UK-0264 · UK · Visitor · сбор документов")
        assertContains(card, "FR-0181 · France · Schengen · закрыт: одобрено")
        assertContains(card, "40 000 ₽")

        assertContains(card, "Всего кейсов: 3")
        assertContains(card, "выручка: 95 000 ₽") // 40000 + 20000 + 35000
        assertContains(card, "последняя страна: USA") // latest by created_at
        // Fallback last-contact = the latest case's date (USA, created TEST_NOW + 2 days).
        assertContains(card, "Последнее обращение: 17 сентября 2026")
    }

    @Test
    fun `an explicit last contact date is used instead of the latest case date`(): Unit = runBlocking {
        val created = clients.create(ClientDraft(fullName = "Пётр Петров"))
        clients.setLastContactDate(created.id, "01.03.2027")
        // Re-read: setLastContactDate wrote to the DB, the create() object is stale.
        val client = clients.findById(created.id)!!
        addCase(client.id, "DE-1", "Germany", "Schengen", 10000)

        val card = view.cardText(client, cases.casesOfClient(client.id))
        assertContains(card, "Последнее обращение: 01.03.2027")
    }

    @Test
    fun `a client with no cases shows an empty history and hides blank fields`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Новый Клиент"))

        val card = view.cardText(client, cases.casesOfClient(client.id))
        assertContains(card, "📇 Новый Клиент (CL-0001)")
        assertContains(card, "Кейсов пока нет")
        assertFalse(card.contains("Всего кейсов"), "no aggregates without cases")
        // The renderer's core promise: blank optional fields show no label at all.
        assertFalse(card.contains("Телефон:"))
        assertFalse(card.contains("Email:"))
        assertFalse(card.contains("Telegram:"))
        assertFalse(card.contains("Family ID:"))
    }

    @Test
    fun `card carries new-case and edit buttons addressed to this client`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Анна Иванова"))

        val message = view.card(client, cases.casesOfClient(client.id))

        // The card text is what cardText produces; the buttons turn it into a card.
        assertContains(message.text, "📇 Анна Иванова (CL-0001)")
        val row = message.keyboard.single()
        assertEquals("case:new:${client.id.value}", row[0].callbackData)
        assertEquals("✏️ Редактировать", row[1].label)
        assertEquals("client:edit:${client.id.value}", row[1].callbackData)
    }

    @Test
    fun `history renders the generated code, zero-cost and refused states`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Игорь Тестов"))
        // A client-linked case with a blank code gets one generated ("UK-0001");
        // zero cost -> no money chip; blank stage -> "в работе".
        addCase(client.id, code = "", country = "UK", visa = "Visitor", cost = 0)
        val refused = addCase(client.id, code = "FR-9", country = "France", visa = "Schengen", cost = 5000)
        cases.close(refused.id, Case.Outcome.REFUSED)

        val card = view.cardText(client, cases.casesOfClient(client.id))
        assertContains(card, "UK-0001 · UK · Visitor · в работе")
        val freeLine = card.lines().single { it.contains("UK-0001") }
        assertFalse(freeLine.contains("₽"), "a zero-cost case shows no money chip")
        assertContains(card, "FR-9 · France · Schengen · закрыт: отказ · 5 000 ₽")
    }

    @Test
    fun `a code-less case still renders, falling back to its numeric id`(): Unit = runBlocking {
        // The renderer never assumes a code is present: fed a bare Case (as a
        // future non-repo path might build), it shows "#<id>" instead of a gap.
        val client = clients.create(ClientDraft(fullName = "Игорь Тестов"))
        val card = view.cardText(client, listOf(bareCase(id = 7, code = "", country = "UK")))

        assertContains(card, "#7 · UK · Visitor · в работе")
    }

    private fun bareCase(id: Long, code: String, country: String) = Case(
        id = CaseId(id),
        clientId = ClientId(1),
        code = code,
        clientName = "Игорь Тестов",
        country = country,
        visaType = "Visitor",
        tripDates = "",
        cost = 0,
        paidAmount = 0,
        paid = false,
        stage = "",
        submissionDate = "",
        status = Case.Status.ACTIVE,
        outcome = null,
        createdAt = TEST_NOW,
        updatedAt = TEST_NOW,
    )
}
