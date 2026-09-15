package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.model.ClientId
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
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

        val card = view.card(client, cases.casesOfClient(client.id))

        assertContains(card, "📇 Анна Иванова (CL-0001)")
        assertContains(card, "Telegram: @anna")
        assertContains(card, "Family ID: FAM-001")

        assertContains(card, "UK-0264 · UK · Visitor · сбор документов")
        assertContains(card, "FR-0181 · France · Schengen · закрыт: одобрено")
        assertContains(card, "40 000 ₽")

        assertContains(card, "Всего кейсов: 3")
        assertContains(card, "выручка: 95 000 ₽") // 40000 + 20000 + 35000
        assertContains(card, "последняя страна: USA") // latest by created_at
        assertContains(card, "Последнее обращение:") // falls back to the latest case date
    }

    @Test
    fun `an explicit last contact date is used instead of the latest case date`(): Unit = runBlocking {
        val created = clients.create(ClientDraft(fullName = "Пётр Петров"))
        clients.setLastContactDate(created.id, "01.03.2027")
        // Re-read: setLastContactDate wrote to the DB, the create() object is stale.
        val client = clients.findById(created.id)!!
        addCase(client.id, "DE-1", "Germany", "Schengen", 10000)

        val card = view.card(client, cases.casesOfClient(client.id))
        assertContains(card, "Последнее обращение: 01.03.2027")
    }

    @Test
    fun `a client with no cases shows an empty history and no aggregates`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Новый Клиент"))

        val card = view.card(client, cases.casesOfClient(client.id))
        assertContains(card, "📇 Новый Клиент (CL-0001)")
        assertContains(card, "Кейсов пока нет")
        assertFalse(card.contains("Всего кейсов"), "no aggregates without cases")
    }
}
