package com.talashko.tasks.feature.case.adapter.persistence

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.explain
import com.talashko.tasks.markSent
import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.model.ClientId
import com.talashko.tasks.feature.case.model.DocumentDraft
import com.talashko.tasks.platform.db.select
import com.talashko.tasks.platform.db.update
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

class SqliteCaseRepositoryTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val repository = SqliteCaseRepository(fixture.database, clock)
    private val clients = SqliteClientRepository(fixture.database, clock)

    @AfterTest
    fun tearDown() = fixture.close()

    @Test
    fun `findByCode tolerates a missing hyphen, case and spaces`(): Unit = runBlocking {
        repository.create(CaseDraft("Иван", "UK", code = "UK-0264", initialActions = listOf(ActionDraft("x", TEST_NOW))))
        for (q in listOf("UK-0264", "uk0264", "UK0264", " uk 0264 ")) {
            assertEquals("UK-0264", repository.findByCode(q)?.code, "«$q» should resolve to UK-0264")
        }
        assertNull(repository.findByCode("UK-0000"), "a different code finds nothing")
        assertNull(repository.findByCode(""), "empty finds nothing")
    }

    @Test
    fun `receivePayment adds to paid, upgrades paid, and applies only once`(): Unit = runBlocking {
        val case = repository.create(
            CaseDraft(
                clientName = "Иван",
                country = "UK",
                cost = 40000,
                initialActions = listOf(ActionDraft("оплата", TEST_NOW, isPayment = true)),
            ),
        )
        val actionId = repository.card(case.id)!!.actions.single().id

        // A partial payment accumulates but does not mark the case paid.
        assertTrue(repository.receivePayment(actionId, 15000))
        repository.findById(case.id)!!.let {
            assertEquals(15000, it.paidAmount)
            assertFalse(it.paid)
        }
        // The action is DONE now, so a repeat records nothing (idempotency guard).
        assertFalse(repository.receivePayment(actionId, 15000), "a closed action takes no more money")
        assertEquals(15000, repository.findById(case.id)!!.paidAmount, "no double count")
    }

    @Test
    fun `a case round-trips its client link and money fields`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Анна Иванова"))
        val case = repository.create(
            draft(name = "Анна Иванова", country = "UK").copy(
                clientId = client.id,
                code = "UK-0264",
                visaType = "Visitor",
                // Distinct on purpose: equal values could not catch a cost/paid
                // transposition on the write or the read path.
                cost = 40000,
                paidAmount = 15000,
            ),
        )
        // Read from the DB (not the in-memory object create() returned), so a
        // wrong column write/read is caught here.
        val read = repository.findById(case.id)!!
        assertEquals(client.id, read.clientId)
        assertEquals("UK-0264", read.code)
        assertEquals("Visitor", read.visaType)
        assertEquals(40000, read.cost)
        assertEquals(15000, read.paidAmount)
        assertEquals(case, read, "what create returns must equal what findById reads")
    }

    @Test
    fun `casesOfClient returns only that client's cases, oldest first`(): Unit = runBlocking {
        val a = clients.create(ClientDraft(fullName = "Анна"))
        val b = clients.create(ClientDraft(fullName = "Борис"))
        repository.create(draft(name = "Анна", country = "UK").copy(clientId = a.id, code = "UK-1"))
        repository.create(draft(name = "Анна", country = "FR").copy(clientId = a.id, code = "FR-2"))
        repository.create(draft(name = "Борис", country = "US").copy(clientId = b.id, code = "US-3"))
        // A legacy client-less case belongs to no one.
        repository.create(draft(name = "Ничей", country = "DE"))

        assertEquals(listOf("UK-1", "FR-2"), repository.casesOfClient(a.id).map { it.code })
        assertEquals(listOf("US-3"), repository.casesOfClient(b.id).map { it.code })
    }

    @Test
    fun `a client-linked case with no explicit code gets a generated country code`(): Unit = runBlocking {
        val client = clients.create(ClientDraft(fullName = "Анна"))
        // Country entered as a lowercase code; it is upper-cased and the id zero-padded.
        val case = repository.create(draft(name = "Анна", country = "uk").copy(clientId = client.id))
        assertEquals("UK-${"%04d".format(case.id.value)}", case.code)
        assertEquals(case.code, repository.findById(case.id)!!.code)

        // A legacy client-less case gets no code.
        val orphan = repository.create(draft(name = "Ничей", country = "DE"))
        assertEquals("", orphan.code)
    }

    private fun draft(
        name: String = "Кирилл Талашко",
        country: String = "США",
        documents: List<DocumentDraft> = emptyList(),
        firstAction: ActionDraft? = ActionDraft("заполнить лк", TEST_NOW + 3.days),
    ) = CaseDraft(
        clientName = name,
        country = country,
        tripDates = "декабрь 2026",
        documents = documents,
        initialActions = listOfNotNull(firstAction),
    )

    // --- creation ---------------------------------------------------------

    @Test
    fun `creates case with documents and first action in one go`(): Unit = runBlocking {
        val case = repository.create(
            draft(
                documents = listOf(
                    DocumentDraft("справка с работы", received = true),
                    DocumentDraft("загранпаспорт", received = false),
                ),
            ),
        )

        val card = assertNotNull(repository.card(case.id))
        assertEquals("Кирилл Талашко", card.case.clientName)
        assertEquals(Case.Status.ACTIVE, card.case.status)
        assertNull(card.case.outcome)
        assertEquals(1, card.actions.size)
        assertEquals("заполнить лк", card.actions.single().text)
        assertEquals(Action.Status.PENDING, card.actions.single().status)
        assertEquals(listOf("загранпаспорт", "справка с работы"), card.documents.map { it.name }.sorted())
    }

    @Test
    fun `rejects a blank client name before touching the database`(): Unit = runBlocking {
        assertFailsWith<IllegalArgumentException> { repository.create(draft(name = "   ")) }
        assertEquals(0, repository.listActive().size)
    }

    @Test
    fun `create persists every initial action in one transaction`(): Unit = runBlocking {
        // The unpaid-intake case: two actions must both land atomically.
        val case = repository.create(
            draft(firstAction = null).copy(
                initialActions = listOf(
                    ActionDraft("заполнить лк", TEST_NOW + 3.days),
                    ActionDraft("уточнить оплату", TEST_NOW + 2.days),
                ),
            ),
        )
        val texts = repository.card(case.id)!!.actions.map { it.text }.toSet()
        assertEquals(setOf("заполнить лк", "уточнить оплату"), texts)
    }

    @Test
    fun `a failing create leaves nothing behind`(): Unit = runBlocking {
        // A blank document name trips a require() after the case row is already
        // inserted. The transaction must take that row back down with it -
        // otherwise a client exists with neither documents nor a reminder.
        assertFailsWith<IllegalArgumentException> {
            repository.create(draft(documents = listOf(DocumentDraft("  ", received = false))))
        }
        assertEquals(0, repository.listActive().size)
    }

    // --- dispatch and idempotency ----------------------------------------

    @Test
    fun `findDue returns only reminders that are ripe and unannounced`(): Unit = runBlocking {
        val case = repository.create(draft(firstAction = ActionDraft("заполнить лк", TEST_NOW + 1.days)))
        val future = repository.create(
            draft(name = "Анна П.", country = "Испания", firstAction = ActionDraft("подача", TEST_NOW + 10.days)),
        )

        assertEquals(0, repository.findDue(TEST_NOW).size, "nothing is due yet")

        val due = repository.findDue(TEST_NOW + 2.days)
        assertEquals(1, due.size)
        assertEquals(case.id, due.single().caseId)
        assertEquals("Кирилл Талашко", due.single().clientName)
        assertEquals("США", due.single().country, "the join must carry the country, not a second query")

        // Once announced it drops out, even though it is still due.
        assertTrue(repository.markSent(due.single().action, TEST_NOW + 2.days))
        assertEquals(0, repository.findDue(TEST_NOW + 2.days).size)

        assertEquals(1, repository.findDue(future.createdAt + 20.days).size, "the far one shows up later")
    }

    @Test
    fun `markNotified is idempotent`(): Unit = runBlocking {
        val case = repository.create(draft(firstAction = ActionDraft("заполнить лк", TEST_NOW)))
        val action = repository.card(case.id)!!.actions.single()

        assertTrue(repository.markSent(action, TEST_NOW), "first send is recorded")
        assertFalse(repository.markSent(action, TEST_NOW + 1.hours), "second attempt is refused")

        // The original timestamp survives - this is the fact a restart relies on.
        assertEquals(TEST_NOW, repository.findAction(action.id)!!.notifiedAt)
    }

    @Test
    fun `completeAction refuses a second press of the same button`(): Unit = runBlocking {
        val case = repository.create(draft())
        val action = repository.card(case.id)!!.actions.single()

        assertTrue(repository.completeAction(action.id, Action.Status.DONE, TEST_NOW))
        assertFalse(
            repository.completeAction(action.id, Action.Status.DONE, TEST_NOW + 1.days),
            "a button in a month-old message must not reopen the checkpoint",
        )

        val stored = repository.findAction(action.id)!!
        assertEquals(Action.Status.DONE, stored.status)
        assertEquals(TEST_NOW, stored.completedAt)
    }

    @Test
    fun `completing an action refuses PENDING as a target state`(): Unit = runBlocking {
        val case = repository.create(draft())
        val action = repository.card(case.id)!!.actions.single()
        assertFailsWith<IllegalArgumentException> {
            repository.completeAction(action.id, Action.Status.PENDING, TEST_NOW)
        }
    }

    @Test
    fun `rescheduling re-arms a reminder that was already announced`(): Unit = runBlocking {
        val case = repository.create(draft(firstAction = ActionDraft("заполнить лк", TEST_NOW)))
        val action = repository.card(case.id)!!.actions.single()
        repository.markSent(action, TEST_NOW)

        assertTrue(repository.rescheduleAction(action.id, TEST_NOW + 7.days, timed = false))

        val stored = repository.findAction(action.id)!!
        assertNull(stored.notifiedAt, "snoozing must clear notified_at or the reminder never fires again")
        assertEquals(TEST_NOW + 7.days, stored.remindAt)
        assertEquals(1, repository.findDue(TEST_NOW + 8.days).size)
    }

    @Test
    fun `markNotified is a no-op if the reminder was rescheduled in the send gap`(): Unit = runBlocking {
        // Debt #2: dispatch reads remind_at=TEST_NOW, sends; before it records,
        // the owner taps [Отложить] and reschedules. Recording must then miss, so
        // the snoozed reminder is not silently swallowed.
        val case = repository.create(draft(firstAction = ActionDraft("заполнить лк", TEST_NOW)))
        val action = repository.card(case.id)!!.actions.single()

        repository.rescheduleAction(action.id, TEST_NOW + 7.days, timed = false)

        assertFalse(
            repository.markNotified(action.id, expectedRemindAt = TEST_NOW, at = TEST_NOW),
            "marking with the stale observed remind_at must be a no-op",
        )
        assertNull(repository.findAction(action.id)!!.notifiedAt, "the rescheduled reminder stays armed")
    }

    @Test
    fun `rescheduling stores the caller's timed flag`(): Unit = runBlocking {
        // A snooze passes false (back to the 09:00 digest); the card's 🕒 edit
        // passes what was typed, so an explicit "15:30" survives the move.
        val case = repository.create(
            draft(firstAction = ActionDraft("позвонить", TEST_NOW, timed = true)),
        )
        val action = repository.card(case.id)!!.actions.single()
        assertTrue(action.timed)

        repository.rescheduleAction(action.id, TEST_NOW + 3.days, timed = false)
        assertFalse(repository.findAction(action.id)!!.timed, "a snoozed reminder becomes an untimed digest one")

        repository.rescheduleAction(action.id, TEST_NOW + 4.days, timed = true)
        assertTrue(repository.findAction(action.id)!!.timed, "the 🕒 edit keeps an explicit time of day")
    }

    @Test
    fun `setActionText rewrites a pending action but not a closed one`(): Unit = runBlocking {
        val case = repository.create(draft(firstAction = ActionDraft("заполнить лк", TEST_NOW)))
        val action = repository.card(case.id)!!.actions.single()

        assertTrue(repository.setActionText(action.id, "дослать справку"))
        assertEquals("дослать справку", repository.findAction(action.id)!!.text)

        repository.completeAction(action.id, Action.Status.DONE, TEST_NOW)
        assertFalse(repository.setActionText(action.id, "поздно"), "a closed action is frozen")
        assertEquals("дослать справку", repository.findAction(action.id)!!.text, "the refused write changed nothing")
    }

    // --- stalled ----------------------------------------------------------

    @Test
    fun `findStalled reports announced but unconfirmed actions`(): Unit = runBlocking {
        val stalled = repository.create(draft(name = "Мария К.", country = "Германия"))
        val fresh = repository.create(draft(name = "Игорь С.", country = "Италия"))

        repository.markSent(repository.card(stalled.id)!!.actions.single(), TEST_NOW)
        repository.markSent(repository.card(fresh.id)!!.actions.single(), TEST_NOW + 5.days)

        val result = repository.findStalled(now = TEST_NOW + 6.days, threshold = 3.days)

        assertEquals(1, result.size)
        assertEquals("Мария К.", result.single().clientName)
    }

    @Test
    fun `a closed case never appears in the stalled block`(): Unit = runBlocking {
        // Section 6 closes a case while deliberately leaving one last PENDING
        // action ("отзыв / фото визы"). If that action is never confirmed, an
        // unfiltered query would nag about a finished case forever.
        val case = repository.create(draft())
        repository.markSent(repository.card(case.id)!!.actions.single(), TEST_NOW)
        assertEquals(1, repository.findStalled(TEST_NOW + 6.days, threshold = 3.days).size)

        repository.close(case.id, Case.Outcome.APPROVED)

        assertEquals(0, repository.findStalled(TEST_NOW + 6.days, threshold = 3.days).size)
    }

    @Test
    fun `a confirmed action is never stalled`(): Unit = runBlocking {
        val case = repository.create(draft())
        val action = repository.card(case.id)!!.actions.single()
        repository.markSent(action, TEST_NOW)
        repository.completeAction(action.id, Action.Status.DONE, TEST_NOW + 1.hours)

        assertEquals(0, repository.findStalled(TEST_NOW + 30.days, threshold = 3.days).size)
    }

    // --- windows (/today, /week) ------------------------------------------

    @Test
    fun `findScheduledBetween is half-open and ignores announced state`(): Unit = runBlocking {
        val early = repository.create(draft(name = "Ранний", firstAction = ActionDraft("шаг", TEST_NOW)))
        repository.create(draft(name = "Поздний", firstAction = ActionDraft("шаг", TEST_NOW + 1.days)))

        // Already announced actions still belong in "what is on today" - unlike
        // the dispatch query, this one must not filter on notified_at.
        repository.markSent(repository.card(early.id)!!.actions.single(), TEST_NOW)

        val window = repository.findScheduledBetween(TEST_NOW, TEST_NOW + 1.days)
        assertEquals(listOf("Ранний"), window.map { it.clientName }, "[from, until) excludes the upper bound")

        val next = repository.findScheduledBetween(TEST_NOW + 1.days, TEST_NOW + 2.days)
        assertEquals(listOf("Поздний"), next.map { it.clientName }, "and includes the lower bound")
    }

    @Test
    fun `a completed action drops out of the window`(): Unit = runBlocking {
        val case = repository.create(draft(firstAction = ActionDraft("шаг", TEST_NOW)))
        repository.completeAction(repository.card(case.id)!!.actions.single().id, Action.Status.DONE, TEST_NOW)

        assertEquals(0, repository.findScheduledBetween(TEST_NOW, TEST_NOW + 1.days).size)
    }

    // --- search -----------------------------------------------------------

    @Test
    fun `search matches Cyrillic regardless of case`(): Unit = runBlocking {
        repository.create(draft(name = "Кирилл Талашко"))

        // SQLite's own lower()/NOCASE are ASCII-only, so this only works
        // because the folded copy is written from Kotlin.
        for (query in listOf("талашко", "ТАЛАШКО", "ТаЛаШкО", "Кирилл")) {
            assertEquals(1, repository.search(query).size, "query '$query' should match")
        }
        assertEquals(0, repository.search("Иванов").size)
    }

    @Test
    fun `search treats wildcards as literal text`(): Unit = runBlocking {
        repository.create(draft(name = "Кирилл Талашко"))
        repository.create(draft(name = "Скидка 100%"))

        // Without escaping, '%' would match every client on file.
        assertEquals(1, repository.search("%").size)
        assertEquals(1, repository.search("100%").size)
        assertEquals(0, repository.search("_").size)
    }

    // --- updated_at / export freshness -----------------------------------

    @Test
    fun `adding an action bumps the case timestamp`(): Unit = runBlocking {
        // The Sheets export decides whether to run from MAX(updated_at) on
        // cases. If appending an action left that untouched, the spreadsheet
        // would silently stop reflecting reality.
        val case = repository.create(draft())
        val before = repository.findById(case.id)!!.updatedAt

        clock.advance(1.hours)
        repository.addAction(case.id, ActionDraft("записаться на интервью", TEST_NOW + 14.days))

        assertTrue(repository.findById(case.id)!!.updatedAt > before)
    }

    @Test
    fun `marking a reminder as sent bumps the case timestamp`(): Unit = runBlocking {
        val case = repository.create(draft(firstAction = ActionDraft("заполнить лк", TEST_NOW)))
        val action = repository.card(case.id)!!.actions.single()
        val before = repository.findById(case.id)!!.updatedAt

        clock.advance(1.hours)
        repository.markSent(action, clock.now())

        assertTrue(repository.findById(case.id)!!.updatedAt > before)
    }

    @Test
    fun `a refused update does not bump the timestamp`(): Unit = runBlocking {
        val case = repository.create(draft(firstAction = ActionDraft("заполнить лк", TEST_NOW)))
        val action = repository.card(case.id)!!.actions.single()
        repository.markSent(action, TEST_NOW)
        val after = repository.findById(case.id)!!.updatedAt

        clock.advance(5.hours)
        repository.markSent(action, clock.now())

        assertEquals(after, repository.findById(case.id)!!.updatedAt, "a no-op must not look like a change")
    }

    // --- closing ----------------------------------------------------------

    @Test
    fun `closing records the outcome once`(): Unit = runBlocking {
        val case = repository.create(draft())

        assertTrue(repository.close(case.id, Case.Outcome.APPROVED))
        assertFalse(repository.close(case.id, Case.Outcome.REFUSED), "an outcome must not be overwritten")

        val stored = repository.findById(case.id)!!
        assertEquals(Case.Status.CLOSED, stored.status)
        assertEquals(Case.Outcome.APPROVED, stored.outcome)
    }

    @Test
    fun `a cancelled case closes without an outcome`(): Unit = runBlocking {
        val case = repository.create(draft())
        assertTrue(repository.close(case.id, outcome = null))

        val stored = repository.findById(case.id)!!
        assertEquals(Case.Status.CLOSED, stored.status)
        assertNull(stored.outcome)
    }

    @Test
    fun `closed cases drop out of the active list`(): Unit = runBlocking {
        val closed = repository.create(draft(name = "Закрытый Клиент"))
        repository.create(draft(name = "Активный Клиент"))
        repository.close(closed.id, Case.Outcome.APPROVED)

        assertEquals(listOf("Активный Клиент"), repository.listActive().map { it.clientName })
    }

    // --- documents --------------------------------------------------------

    @Test
    fun `putDocument inserts then updates the same name`(): Unit = runBlocking {
        val case = repository.create(draft())

        repository.putDocument(case.id, DocumentDraft("справка с работы", received = false))
        repository.putDocument(case.id, DocumentDraft("справка с работы", received = true))

        val documents = repository.documentsOf(case.id)
        assertEquals(1, documents.size, "the same document must not be stored twice")
        assertTrue(documents.single().received)
    }

    @Test
    fun `what create returns equals what the database gives back`(): Unit = runBlocking {
        // The clock is deliberately off a whole second here. Timestamps are
        // stored as epoch seconds, so without truncation the returned object
        // would carry milliseconds the row does not have, and the two would
        // compare unequal for the rest of their lives.
        clock.instant = TEST_NOW + 244.milliseconds

        val created = repository.create(draft(firstAction = ActionDraft("шаг", TEST_NOW + 733.milliseconds)))

        assertEquals(created, repository.findById(created.id))
        assertEquals(
            repository.card(created.id)!!.actions.single(),
            repository.findAction(repository.card(created.id)!!.actions.single().id),
        )
    }

    // --- schema-level guarantees -----------------------------------------

    @Test
    fun `deleting a case takes its actions and documents with it`(): Unit = runBlocking {
        val case = repository.create(draft(documents = listOf(DocumentDraft("загранпаспорт", false))))

        // Direct SQL: the repository deliberately offers no delete. This checks
        // that ON DELETE CASCADE is actually enforced, which it only is because
        // PRAGMA foreign_keys is switched on for every connection.
        fixture.database.transaction { conn ->
            conn.select("DELETE FROM cases WHERE id = ${case.id.value} RETURNING id") { it.getLong(1) }
        }

        assertEquals(0, repository.documentsOf(case.id).size)
        assertNull(repository.card(case.id))
    }

    @Test
    fun `the dispatch query uses the partial index`(): Unit = runBlocking {
        // Guards the index, not the result. If someone later drops the
        // status = 'PENDING' predicate from the query, SQLite silently falls
        // back to a full scan - correct, and quietly slower every single hour.
        //
        // Seeded with enough rows to be a realistic plan: on a two-row table a
        // scan genuinely is cheaper, and the planner is right to pick it.
        fixture.database.transaction { conn ->
            for (i in 1..300) {
                conn.update(
                    """
                    INSERT INTO cases(client_name, client_name_lc, country, created_at, updated_at)
                    VALUES (?, ?, 'США', 1000, 1000)
                    """.trimIndent(),
                    "Клиент $i", "клиент $i",
                )
                conn.update(
                    """
                    INSERT INTO actions(case_id, text, remind_at, status, notified_at, completed_at, created_at)
                    VALUES (?, 'шаг', ?, ?, NULL, ?, 1000)
                    """.trimIndent(),
                    i.toLong(),
                    2000L + i,
                    if (i % 10 == 0) "PENDING" else "DONE",
                    if (i % 10 == 0) null else 3000L,
                )
            }
        }

        val dispatchPlan = fixture.database.explain(
            """
            SELECT a.id FROM actions a JOIN cases c ON c.id = a.case_id
            WHERE a.status = 'PENDING' AND a.notified_at IS NULL AND a.remind_at <= 2500
            ORDER BY a.remind_at, a.id
            """.trimIndent(),
        )
        assertContains(dispatchPlan, "idx_actions_pending", message = "dispatch plan: $dispatchPlan")
        // The index is (remind_at) on a rowid table, so it is physically
        // ordered by (remind_at, id) - exactly the ORDER BY. If a future edit
        // makes SQLite sort by hand, this catches it.
        assertFalse(
            dispatchPlan.contains("TEMP B-TREE"),
            "dispatch should read in index order, not sort: $dispatchPlan",
        )

        val stalledPlan = fixture.database.explain(
            """
            SELECT a.id FROM actions a JOIN cases c ON c.id = a.case_id
            WHERE a.status = 'PENDING' AND a.notified_at IS NOT NULL AND a.notified_at < 2500
              AND c.status = 'ACTIVE'
            ORDER BY a.notified_at, a.id
            """.trimIndent(),
        )
        assertContains(stalledPlan, "idx_actions_stalled", message = "stalled plan: $stalledPlan")

        // The /today window is the reason idx_actions_pending has a weak
        // predicate. Narrowing it to "AND notified_at IS NULL" would still
        // serve dispatch, so only this assertion would notice the loss.
        val windowPlan = fixture.database.explain(
            """
            SELECT a.id FROM actions a JOIN cases c ON c.id = a.case_id
            WHERE a.status = 'PENDING' AND a.remind_at >= 2000 AND a.remind_at < 2500
            ORDER BY a.remind_at, a.id
            """.trimIndent(),
        )
        assertContains(windowPlan, "idx_actions_pending", message = "window plan: $windowPlan")
        assertFalse(
            windowPlan.contains("TEMP B-TREE"),
            "/today should read in index order, not sort: $windowPlan",
        )
    }

    @Test
    fun `the case card lookup uses the by-case index`(): Unit = runBlocking {
        val case = repository.create(draft())
        val plan = fixture.database.explain(
            "SELECT id FROM actions WHERE case_id = ${case.id.value} ORDER BY remind_at, id",
        )
        assertContains(plan, "idx_actions_by_case", message = "card plan: $plan")
    }
}
