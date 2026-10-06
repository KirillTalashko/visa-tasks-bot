package com.talashko.tasks.feature.case.port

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
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Persistence for the case feature. Declared here, in the feature's own domain,
 * and implemented outside in `adapter/persistence` - the domain must not know
 * that SQLite exists.
 *
 * Two conventions run through this interface:
 *
 * * `suspend` is a reminder that a blocking JDBC driver sits behind it and the
 *   call belongs on Dispatchers.IO.
 *
 * * Timestamps that are BUSINESS FACTS ("the reminder went out at 09:00") are
 *   passed in by the caller, because only the caller knows when the thing
 *   actually happened. Bookkeeping timestamps (created_at, updated_at) are
 *   stamped by the implementation from its own Clock - the domain has no
 *   opinion about them, and passing them in would let a caller record a case as
 *   having been updated yesterday.
 *
 * Methods that change one row return Boolean: true if a row actually changed.
 * That is not decoration - "was this reminder already marked as sent?" is the
 * question that keeps a restart from sending everything twice.
 */
interface CaseRepository {

    // --- cases ------------------------------------------------------------

    /**
     * Creates the case, its documents and its first action as ONE transaction.
     * A half-created case - a client with no reminder attached - is exactly the
     * kind of row that goes unnoticed until a deadline is missed.
     */
    suspend fun create(draft: CaseDraft): Case

    suspend fun findById(id: CaseId): Case?

    /** Looks up by the human-readable code, e.g. "UK-0264"; null if none. Case-insensitive. */
    suspend fun findByCode(code: String): Case?

    /** The case plus every action and document: what `/case` renders. */
    suspend fun card(id: CaseId): CaseCard?

    /**
     * Case-insensitive substring match on the client name, Cyrillic included.
     * `%` and `_` in [query] are matched literally, not as wildcards.
     */
    suspend fun search(query: String): List<Case>

    suspend fun listActive(): List<Case>

    /** Every case, active and closed, oldest first - the full backup export reads this. */
    suspend fun listAll(): List<Case>

    /** A client's cases, oldest first - the client card's visa history. */
    suspend fun casesOfClient(clientId: ClientId): List<Case>

    /**
     * Propagates a client rename to all of their cases. A case stores a
     * denormalized [Case.clientName] (plus a folded copy for search) snapshotted at
     * creation, so when the client's name is edited it must be pushed here too, or
     * case search, the digest and the Cases sheet keep showing the old name.
     * Returns how many cases were updated (0 if the client has none - not a failure).
     */
    suspend fun setClientName(clientId: ClientId, name: String): Int

    /** Returns false only if no such case exists; writing the same value again counts as a write. */
    suspend fun setPaid(id: CaseId, paid: Boolean): Boolean

    /** Same contract as [setPaid]. All three edit the free-text fields via /edit. */
    suspend fun setStage(id: CaseId, stage: String): Boolean

    /** Same contract as [setPaid]. */
    suspend fun setTripDates(id: CaseId, tripDates: String): Boolean

    /** Same contract as [setPaid]. */
    suspend fun setSubmissionDate(id: CaseId, submissionDate: String): Boolean

    /**
     * Closes the case. [outcome] is null for a case that ended without an
     * answer - cancelled, client changed their mind.
     */
    suspend fun close(id: CaseId, outcome: Case.Outcome?): Boolean

    /**
     * Closes the case AND appends one final action in the SAME transaction - the
     * checkpoint's "закрыт → отзыв / фото визы на +3 дня" step. Atomic on
     * purpose: a closed case whose review reminder failed to attach is exactly
     * the half-state that makes the operator re-close and duplicate. Returns
     * false (writing nothing) if the case was not ACTIVE.
     */
    suspend fun closeWithFinalAction(id: CaseId, outcome: Case.Outcome, action: ActionDraft): Boolean

    // --- actions ----------------------------------------------------------

    /** Appends the next step of the chain and touches the case's updated_at. */
    suspend fun addAction(caseId: CaseId, draft: ActionDraft): Action

    /**
     * Records a payment against the action's case: marks the action DONE and adds
     * [amount] to the case's paid_amount, marking it fully paid once the cost is
     * covered. Atomic and idempotent - it applies ONLY while the action is still
     * PENDING, so a reminder answered twice records the money once. Returns false
     * if the action was already closed (nothing recorded).
     */
    suspend fun receivePayment(actionId: ActionId, amount: Int): Boolean

    suspend fun findAction(id: ActionId): Action?

    /**
     * Reminders ready to fire: due, still open, never announced.
     * [limit] caps a single dispatch run so a clock jump cannot turn into a
     * hundred messages at once.
     */
    suspend fun findDue(now: Instant, limit: Int = 100): List<ActionWithClient>

    /**
     * Announced longer than [threshold] ago and still unconfirmed, on ACTIVE
     * cases only. A closed case keeps its final "отзыв / фото визы" action
     * PENDING by design, and that must not nag from the digest forever.
     */
    suspend fun findStalled(now: Instant, threshold: Duration): List<ActionWithClient>

    /** Open actions with a reminder inside [from] until [until] - `/today`, `/week`. */
    suspend fun findScheduledBetween(from: Instant, until: Instant): List<ActionWithClient>

    /**
     * Records that the reminder was sent, at [at].
     *
     * Returns false if it was already marked - which is what makes a second
     * dispatch pass after a crash harmless. Call it immediately after the send
     * succeeds, never in a batch at the end of the loop.
     *
     * [expectedRemindAt] must be the remind_at the dispatcher observed. If the
     * owner rescheduled the action in the gap between the send and this call, its
     * remind_at no longer matches and the mark becomes a no-op - so the snoozed
     * reminder stays armed for its new time instead of being silently swallowed.
     */
    suspend fun markNotified(id: ActionId, expectedRemindAt: Instant, at: Instant): Boolean

    /**
     * Closes an action as DONE or SKIPPED at [at]. Returns false if it was not
     * PENDING any more - the case of a button pressed twice, or a button in a
     * month-old message.
     */
    suspend fun completeAction(id: ActionId, status: Action.Status, at: Instant): Boolean

    /**
     * Moves the reminder ("Отложить", the card's 🕒 edit). Clears notified_at so
     * the action is announced again at the new time; returns false unless it is
     * still PENDING. [timed] says how the new moment is delivered: false - the
     * 09:00 morning digest (every snooze passes this), true - individually at
     * that exact time by the timed dispatch.
     */
    suspend fun rescheduleAction(id: ActionId, remindAt: Instant, timed: Boolean): Boolean

    /**
     * Rewrites a pending action's text (the card's ✏️ edit) - a typo in "что
     * дальше?" is otherwise frozen until the checkpoint. Same contract as
     * [rescheduleAction]: false unless the action is still PENDING.
     */
    suspend fun setActionText(id: ActionId, text: String): Boolean

    // --- documents --------------------------------------------------------

    suspend fun documentsOf(caseId: CaseId): List<Document>

    /**
     * Adds a document, or updates its flag if that name already exists.
     *
     * Returns Unit rather than a Boolean: an upsert always writes, so the flag
     * would be constantly true and mean nothing. A missing case throws on the
     * foreign key instead.
     */
    suspend fun putDocument(caseId: CaseId, draft: DocumentDraft)
}
