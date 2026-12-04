package com.talashko.tasks.feature.case.adapter.persistence

import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.ActionId
import com.talashko.tasks.feature.case.model.ActionWithClient
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseCard
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.model.ClientId
import com.talashko.tasks.feature.case.model.Document
import com.talashko.tasks.feature.case.model.DocumentDraft
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.platform.db.Database
import com.talashko.tasks.platform.db.getBoolean0or1
import com.talashko.tasks.platform.db.getInstant
import com.talashko.tasks.platform.db.getInstantOrNull
import com.talashko.tasks.platform.db.insertReturningId
import com.talashko.tasks.platform.db.select
import com.talashko.tasks.platform.db.selectOne
import com.talashko.tasks.platform.db.toStoredPrecision
import com.talashko.tasks.platform.db.update
import java.sql.Connection
import java.sql.ResultSet
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * SQLite implementation of [CaseRepository].
 *
 * Row -> model mapping lives right here, by hand. No DTO layer: the table and
 * the model still say the same thing, and a mapper would only add a file to
 * keep in sync. Introduce one the day they genuinely diverge.
 *
 * [clock] supplies created_at/updated_at only. Business timestamps arrive as
 * parameters - see the note on [CaseRepository].
 */
class SqliteCaseRepository(
    private val db: Database,
    private val clock: Clock,
) : CaseRepository {

    // --- cases ------------------------------------------------------------

    override suspend fun create(draft: CaseDraft): Case {
        // Validate before opening a transaction: a failed CHECK deep inside a
        // rollback is a much worse error message than this.
        val clientName = draft.clientName.trim()
        val country = draft.country.trim()
        require(clientName.isNotEmpty()) { "clientName must not be blank" }
        require(country.isNotEmpty()) { "country must not be blank" }

        return db.transaction { conn ->
            // Truncated to what the database stores, so the Case returned here
            // is equal to the Case a later findById reads back.
            val now = clock.now().toStoredPrecision()
            val id = conn.insertReturningId(
                """
                INSERT INTO cases(client_id, code, client_name, client_name_lc, country, visa_type,
                                  trip_dates, cost, paid_amount, paid, stage, submission_date,
                                  created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                draft.clientId?.value,
                draft.code,
                clientName,
                // Folded in Kotlin, because SQLite's lower() only handles ASCII.
                clientName.lowercase(),
                country,
                draft.visaType,
                draft.tripDates,
                draft.cost,
                draft.paidAmount,
                draft.paid,
                draft.stage,
                draft.submissionDate,
                now,
                now,
            )

            // A case attached to a client gets a human-readable code "<COUNTRY>-NNNN"
            // (the country entered as a short code, e.g. UK-0264), derived from the
            // id so it is unique by construction. An explicit draft.code (tests /
            // imports) wins; a client-less legacy case gets none.
            val code = draft.code.ifBlank {
                if (draft.clientId != null) "${country.uppercase()}-${"%04d".format(id)}" else ""
            }
            if (code != draft.code) {
                conn.update("UPDATE cases SET code = ? WHERE id = ?", code, id)
            }

            for (document in draft.documents) {
                conn.putDocumentRow(CaseId(id), document)
            }
            for (action in draft.initialActions) {
                conn.insertActionRow(CaseId(id), action, now)
            }

            // The whole point of doing this in one transaction: a client with
            // documents but no reminder is a case that silently goes nowhere.
            Case(
                id = CaseId(id),
                clientId = draft.clientId,
                code = code,
                clientName = clientName,
                country = country,
                visaType = draft.visaType,
                tripDates = draft.tripDates,
                cost = draft.cost,
                paidAmount = draft.paidAmount,
                paid = draft.paid,
                stage = draft.stage,
                submissionDate = draft.submissionDate,
                status = Case.Status.ACTIVE,
                outcome = null,
                createdAt = now,
                updatedAt = now,
            )
        }
    }

    override suspend fun findById(id: CaseId): Case? = db.read { conn ->
        conn.selectOne("SELECT $CASE_COLUMNS FROM cases WHERE id = ?", id.value) { it.toCase() }
    }

    override suspend fun findByCode(code: String): Case? {
        // Tolerate "uk0264" / "UK-0264" / "uk 0264" for the stored "UK-0264": both
        // sides are upper-cased and stripped of the hyphen/spaces before comparing.
        val normalized = code.trim().uppercase().replace("-", "").replace(" ", "")
        if (normalized.isEmpty()) return null // an empty code column must never match a blank query
        return db.read { conn ->
            conn.selectOne(
                "SELECT $CASE_COLUMNS FROM cases WHERE code <> '' AND UPPER(REPLACE(code, '-', '')) = ?",
                normalized,
            ) { it.toCase() }
        }
    }

    override suspend fun card(id: CaseId): CaseCard? = db.read { conn ->
        val case = conn.selectOne("SELECT $CASE_COLUMNS FROM cases WHERE id = ?", id.value) { it.toCase() }
            ?: return@read null

        // Three queries, not one per action: constant cost, no N+1.
        val actions = conn.select(
            "SELECT $ACTION_COLUMNS FROM actions WHERE case_id = ? ORDER BY remind_at, id",
            id.value,
        ) { it.toAction() }

        val documents = conn.select(
            "SELECT case_id, name, received FROM documents WHERE case_id = ? ORDER BY received, name",
            id.value,
        ) { it.toDocument() }

        CaseCard(case, actions, documents)
    }

    override suspend fun search(query: String): List<Case> {
        val needle = escapeLike(query.trim().lowercase())
        if (needle.isEmpty()) return emptyList()
        return db.read { conn ->
            conn.select(
                """
                SELECT $CASE_COLUMNS FROM cases
                WHERE client_name_lc LIKE '%' || ? || '%' ESCAPE '\'
                ORDER BY status, client_name
                """.trimIndent(),
                needle,
            ) { it.toCase() }
        }
    }

    override suspend fun listActive(): List<Case> = db.read { conn ->
        conn.select(
            "SELECT $CASE_COLUMNS FROM cases WHERE status = 'ACTIVE' ORDER BY client_name",
        ) { it.toCase() }
    }

    override suspend fun listAll(): List<Case> = db.read { conn ->
        conn.select(
            "SELECT $CASE_COLUMNS FROM cases ORDER BY created_at, id",
        ) { it.toCase() }
    }

    override suspend fun casesOfClient(clientId: ClientId): List<Case> = db.read { conn ->
        conn.select(
            "SELECT $CASE_COLUMNS FROM cases WHERE client_id = ? ORDER BY created_at, id",
            clientId.value,
        ) { it.toCase() }
    }

    override suspend fun setPaid(id: CaseId, paid: Boolean): Boolean = db.transaction { conn ->
        conn.update(
            "UPDATE cases SET paid = ?, updated_at = ? WHERE id = ?",
            paid, clock.now(), id.value,
        ) > 0
    }

    override suspend fun setClientName(clientId: ClientId, name: String): Int = db.transaction { conn ->
        // client_name_lc must move with it (folded in Kotlin - SQLite lower() is ASCII-only),
        // or case search by the new surname would miss these cases.
        conn.update(
            "UPDATE cases SET client_name = ?, client_name_lc = ?, updated_at = ? WHERE client_id = ?",
            name, name.lowercase(), clock.now(), clientId.value,
        )
    }

    override suspend fun setStage(id: CaseId, stage: String): Boolean = db.transaction { conn ->
        conn.update(
            "UPDATE cases SET stage = ?, updated_at = ? WHERE id = ?",
            stage, clock.now(), id.value,
        ) > 0
    }

    override suspend fun setTripDates(id: CaseId, tripDates: String): Boolean = db.transaction { conn ->
        conn.update(
            "UPDATE cases SET trip_dates = ?, updated_at = ? WHERE id = ?",
            tripDates, clock.now(), id.value,
        ) > 0
    }

    override suspend fun setSubmissionDate(id: CaseId, submissionDate: String): Boolean = db.transaction { conn ->
        conn.update(
            "UPDATE cases SET submission_date = ?, updated_at = ? WHERE id = ?",
            submissionDate, clock.now(), id.value,
        ) > 0
    }

    override suspend fun close(id: CaseId, outcome: Case.Outcome?): Boolean = db.transaction { conn ->
        val now = clock.now().toStoredPrecision()
        // `AND status = 'ACTIVE'` makes this idempotent: closing an already
        // closed case reports false instead of overwriting its outcome.
        val closed = conn.update(
            """
            UPDATE cases SET status = 'CLOSED', outcome = ?, updated_at = ?
            WHERE id = ? AND status = 'ACTIVE'
            """.trimIndent(),
            outcome, now, id.value,
        ) > 0
        if (closed) conn.skipPendingActions(id, now)
        closed
    }

    override suspend fun closeWithFinalAction(id: CaseId, outcome: Case.Outcome, action: ActionDraft): Boolean =
        db.transaction { conn ->
            val now = clock.now().toStoredPrecision()
            val closed = conn.update(
                """
                UPDATE cases SET status = 'CLOSED', outcome = ?, updated_at = ?
                WHERE id = ? AND status = 'ACTIVE'
                """.trimIndent(),
                outcome, now, id.value,
            ) > 0
            if (closed) {
                // Retire any leftover reminders (e.g. "уточнить оплату" on an
                // unpaid case) - the case is resolved, they must not keep firing.
                conn.skipPendingActions(id, now)
                // THEN attach the review reminder, left PENDING on purpose: it is
                // the one action that should still fire after close (§6). findDue
                // does not filter case status, so it does - which is exactly why
                // the leftovers had to be skipped first.
                conn.insertActionRow(id, action, now)
            }
            closed
        }

    // --- actions ----------------------------------------------------------

    override suspend fun addAction(caseId: CaseId, draft: ActionDraft): Action {
        require(draft.text.isNotBlank()) { "action text must not be blank" }
        return db.transaction { conn ->
            val now = clock.now().toStoredPrecision()
            val action = conn.insertActionRow(caseId, draft, now)
            // Adding an action changes what the case looks like, so the export
            // must notice. Without this bump MAX(updated_at) stays put and the
            // spreadsheet silently goes stale.
            conn.touchCase(caseId, now)
            action
        }
    }

    override suspend fun findAction(id: ActionId): Action? = db.read { conn ->
        conn.selectOne("SELECT $ACTION_COLUMNS FROM actions WHERE id = ?", id.value) { it.toAction() }
    }

    override suspend fun receivePayment(actionId: ActionId, amount: Int): Boolean = db.transaction { conn ->
        val now = clock.now().toStoredPrecision()
        // Guard on PENDING: a reminder answered twice records the money once (the
        // action stays PENDING and keeps firing until this succeeds).
        val marked = conn.update(
            "UPDATE actions SET status = 'DONE', completed_at = ? WHERE id = ? AND status = 'PENDING'",
            now, actionId.value,
        ) > 0
        if (!marked) return@transaction false

        val caseId = conn.selectOne("SELECT case_id FROM actions WHERE id = ?", actionId.value) { it.getLong("case_id") }
            ?: return@transaction false
        val case = conn.selectOne("SELECT $CASE_COLUMNS FROM cases WHERE id = ?", caseId) { it.toCase() }
            ?: return@transaction false

        // Add the received amount; upgrade "paid" once the cost is covered (never
        // downgrade). A zero/unknown cost cannot be "covered", so paid is unchanged.
        val newPaid = case.paidAmount + amount
        val paid = case.paid || (case.cost > 0 && newPaid >= case.cost)
        conn.update(
            "UPDATE cases SET paid_amount = ?, paid = ?, updated_at = ? WHERE id = ?",
            newPaid, paid, now, caseId,
        )
        true
    }

    override suspend fun findDue(now: Instant, limit: Int): List<ActionWithClient> = db.read { conn ->
        // The WHERE repeats the partial index predicate (status = 'PENDING'),
        // which is what lets the planner use idx_actions_pending.
        conn.select(
            """
            SELECT $JOINED_COLUMNS
            FROM actions a JOIN cases c ON c.id = a.case_id
            WHERE a.status = 'PENDING' AND a.notified_at IS NULL AND a.remind_at <= ?
            ORDER BY a.remind_at, a.id
            LIMIT ?
            """.trimIndent(),
            now, limit,
        ) { it.toActionWithClient() }
    }

    override suspend fun findStalled(now: Instant, threshold: Duration): List<ActionWithClient> = db.read { conn ->
        // `c.status = 'ACTIVE'` matters: closing a case leaves its last action
        // PENDING by design (feature-case.md section 6 ends with an "отзыв /
        // фото визы" reminder on an already closed case). Without this filter
        // a finished case would sit in the "без движения" block forever,
        // nagging about work that is done.
        conn.select(
            """
            SELECT $JOINED_COLUMNS
            FROM actions a JOIN cases c ON c.id = a.case_id
            WHERE a.status = 'PENDING' AND a.notified_at IS NOT NULL AND a.notified_at < ?
              AND c.status = 'ACTIVE'
            ORDER BY a.notified_at, a.id
            """.trimIndent(),
            now - threshold,
        ) { it.toActionWithClient() }
    }

    override suspend fun findScheduledBetween(from: Instant, until: Instant): List<ActionWithClient> =
        db.read { conn ->
            conn.select(
                """
                SELECT $JOINED_COLUMNS
                FROM actions a JOIN cases c ON c.id = a.case_id
                WHERE a.status = 'PENDING' AND a.remind_at >= ? AND a.remind_at < ?
                ORDER BY a.remind_at, a.id
                """.trimIndent(),
                from, until,
            ) { it.toActionWithClient() }
        }

    override suspend fun markNotified(id: ActionId, expectedRemindAt: Instant, at: Instant): Boolean =
        db.transaction { conn ->
            // `AND notified_at IS NULL` is the idempotency guard: after a crash the
            // next dispatch pass returns false for rows already sent. `AND
            // remind_at = ?` is the reschedule guard: if [Отложить] moved the
            // reminder in the send gap, this no longer matches and the mark is a
            // no-op, leaving the snooze intact.
            val changed = conn.update(
                """
                UPDATE actions SET notified_at = ?
                WHERE id = ? AND status = 'PENDING' AND notified_at IS NULL AND remind_at = ?
                """.trimIndent(),
                at, id.value, expectedRemindAt,
            ) > 0
            if (changed) conn.touchCaseOfAction(id, clock.now())
            changed
        }

    override suspend fun completeAction(id: ActionId, status: Action.Status, at: Instant): Boolean {
        require(status != Action.Status.PENDING) { "completeAction needs DONE or SKIPPED, got $status" }
        return db.transaction { conn ->
            // `AND status = 'PENDING'` covers the button pressed twice, and the
            // button in a month-old message that was already dealt with.
            val changed = conn.update(
                """
                UPDATE actions SET status = ?, completed_at = ?
                WHERE id = ? AND status = 'PENDING'
                """.trimIndent(),
                status, at, id.value,
            ) > 0
            if (changed) conn.touchCaseOfAction(id, clock.now())
            changed
        }
    }

    override suspend fun rescheduleAction(id: ActionId, remindAt: Instant, timed: Boolean): Boolean =
        db.transaction { conn ->
            // Clearing notified_at is what re-arms the reminder; leaving it set
            // would snooze the action into silence forever. [timed] follows the new
            // moment: a snooze lands on a 09:00 morning (digest, false), the 🕒 edit
            // passes whatever the operator entered.
            val changed = conn.update(
                """
                UPDATE actions SET remind_at = ?, notified_at = NULL, timed = ?
                WHERE id = ? AND status = 'PENDING'
                """.trimIndent(),
                remindAt, timed, id.value,
            ) > 0
            if (changed) conn.touchCaseOfAction(id, clock.now())
            changed
        }

    override suspend fun setActionText(id: ActionId, text: String): Boolean = db.transaction { conn ->
        val changed = conn.update(
            "UPDATE actions SET text = ? WHERE id = ? AND status = 'PENDING'",
            text, id.value,
        ) > 0
        if (changed) conn.touchCaseOfAction(id, clock.now())
        changed
    }

    // --- documents --------------------------------------------------------

    override suspend fun documentsOf(caseId: CaseId): List<Document> = db.read { conn ->
        conn.select(
            "SELECT case_id, name, received FROM documents WHERE case_id = ? ORDER BY received, name",
            caseId.value,
        ) { it.toDocument() }
    }

    override suspend fun putDocument(caseId: CaseId, draft: DocumentDraft) {
        db.transaction { conn ->
            conn.putDocumentRow(caseId, draft)
            conn.touchCase(caseId, clock.now().toStoredPrecision())
        }
    }

    // --- internals --------------------------------------------------------

    private fun Connection.insertActionRow(caseId: CaseId, draft: ActionDraft, now: Instant): Action {
        val remindAt = draft.remindAt.toStoredPrecision()
        val id = insertReturningId(
            """
            INSERT INTO actions(case_id, text, remind_at, timed, is_payment, created_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            caseId.value, draft.text.trim(), remindAt, draft.timed, draft.isPayment, now,
        )
        return Action(
            id = ActionId(id),
            caseId = caseId,
            text = draft.text.trim(),
            remindAt = remindAt,
            timed = draft.timed,
            isPayment = draft.isPayment,
            status = Action.Status.PENDING,
            notifiedAt = null,
            completedAt = null,
            createdAt = now,
        )
    }

    private fun Connection.putDocumentRow(caseId: CaseId, draft: DocumentDraft) {
        require(draft.name.isNotBlank()) { "document name must not be blank" }
        update(
            """
            INSERT INTO documents(case_id, name, received) VALUES (?, ?, ?)
            ON CONFLICT(case_id, name) DO UPDATE SET received = excluded.received
            """.trimIndent(),
            caseId.value, draft.name.trim(), draft.received,
        )
    }

    /** Marks every still-open action of the case SKIPPED. Used when closing. */
    private fun Connection.skipPendingActions(caseId: CaseId, now: Instant) {
        update(
            "UPDATE actions SET status = 'SKIPPED', completed_at = ? WHERE case_id = ? AND status = 'PENDING'",
            now, caseId.value,
        )
    }

    private fun Connection.touchCase(caseId: CaseId, now: Instant) {
        update("UPDATE cases SET updated_at = ? WHERE id = ?", now, caseId.value)
    }

    /** Same as [touchCase], for when only the action id is at hand. */
    private fun Connection.touchCaseOfAction(actionId: ActionId, now: Instant) {
        update(
            "UPDATE cases SET updated_at = ? WHERE id = (SELECT case_id FROM actions WHERE id = ?)",
            now, actionId.value,
        )
    }

    private companion object {
        // Columns are listed explicitly rather than SELECT *: a future ALTER
        // TABLE then cannot quietly change what these mappers receive.
        const val CASE_COLUMNS =
            "id, client_id, code, client_name, country, visa_type, trip_dates, cost, paid_amount, " +
                "paid, stage, submission_date, status, outcome, created_at, updated_at"

        const val ACTION_COLUMNS =
            "id, case_id, text, remind_at, timed, is_payment, status, notified_at, completed_at, created_at"

        /** Aliased, because actions and cases both have id/status/created_at. */
        const val JOINED_COLUMNS =
            "a.id AS a_id, a.case_id AS a_case_id, a.text AS a_text, a.remind_at AS a_remind_at, " +
                "a.timed AS a_timed, a.is_payment AS a_is_payment, a.status AS a_status, " +
                "a.notified_at AS a_notified_at, a.completed_at AS a_completed_at, a.created_at AS a_created_at, " +
                "c.client_name AS c_client_name, c.country AS c_country"

        fun ResultSet.toCase(): Case {
            // Read client_id first and check wasNull() immediately - it reflects
            // the LAST column read, so any other get() in between would break it.
            val cid = getLong("client_id")
            val clientId = if (wasNull()) null else ClientId(cid)
            return Case(
                id = CaseId(getLong("id")),
                clientId = clientId,
                code = getString("code"),
                clientName = getString("client_name"),
                country = getString("country"),
                visaType = getString("visa_type"),
                tripDates = getString("trip_dates"),
                cost = getInt("cost"),
                paidAmount = getInt("paid_amount"),
                paid = getBoolean0or1("paid"),
                stage = getString("stage"),
                submissionDate = getString("submission_date"),
                status = Case.Status.valueOf(getString("status")),
                outcome = getString("outcome")?.let { Case.Outcome.valueOf(it) },
                createdAt = getInstant("created_at"),
                updatedAt = getInstant("updated_at"),
            )
        }

        fun ResultSet.toAction() = Action(
            id = ActionId(getLong("id")),
            caseId = CaseId(getLong("case_id")),
            text = getString("text"),
            remindAt = getInstant("remind_at"),
            timed = getBoolean0or1("timed"),
            isPayment = getBoolean0or1("is_payment"),
            status = Action.Status.valueOf(getString("status")),
            notifiedAt = getInstantOrNull("notified_at"),
            completedAt = getInstantOrNull("completed_at"),
            createdAt = getInstant("created_at"),
        )

        fun ResultSet.toActionWithClient() = ActionWithClient(
            action = Action(
                id = ActionId(getLong("a_id")),
                caseId = CaseId(getLong("a_case_id")),
                text = getString("a_text"),
                remindAt = getInstant("a_remind_at"),
                timed = getBoolean0or1("a_timed"),
                isPayment = getBoolean0or1("a_is_payment"),
                status = Action.Status.valueOf(getString("a_status")),
                notifiedAt = getInstantOrNull("a_notified_at"),
                completedAt = getInstantOrNull("a_completed_at"),
                createdAt = getInstant("a_created_at"),
            ),
            caseId = CaseId(getLong("a_case_id")),
            clientName = getString("c_client_name"),
            country = getString("c_country"),
        )

        fun ResultSet.toDocument() = Document(
            caseId = CaseId(getLong("case_id")),
            name = getString("name"),
            received = getBoolean0or1("received"),
        )

        /**
         * Makes user input literal inside LIKE. Without this, searching for
         * "100%" would match every client, and "_" would match any character.
         * The backslash must be escaped first, or it would double-escape the
         * escapes added after it.
         */
        fun escapeLike(input: String): String = input
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
    }
}
