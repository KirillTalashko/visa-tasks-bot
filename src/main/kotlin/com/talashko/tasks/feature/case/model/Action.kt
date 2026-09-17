package com.talashko.tasks.feature.case.model

import kotlin.time.Duration
import kotlin.time.Instant

@JvmInline
value class ActionId(val value: Long) {
    override fun toString(): String = value.toString()
}

/**
 * One step in a case's chain: "заполнить лк", "записаться на интервью".
 *
 * The reminder is a property of the action, not a separate entity. Closing one
 * action is what creates the next, so the chain is never planned in advance.
 */
data class Action(
    val id: ActionId,
    val caseId: CaseId,
    val text: String,
    val remindAt: Instant,
    /**
     * Whether [remindAt] carries a meaningful time of day. false = fire at 09:00
     * in the morning digest; true = deliver on its own at that exact time.
     */
    val timed: Boolean,
    /** A payment reminder ("уточнить/получить оплату"): its reminder offers 💰 Получил. */
    val isPayment: Boolean,
    val status: Status,
    /** The bot sent the reminder. Persisted, so a restart does not resend it. */
    val notifiedAt: Instant?,
    /** The human confirmed. The gap from [notifiedAt] to here is "stalled". */
    val completedAt: Instant?,
    val createdAt: Instant,
) {
    init {
        require((status == Status.PENDING) == (completedAt == null)) {
            "status=$status is inconsistent with completedAt=$completedAt"
        }
        require(text.isNotBlank()) { "action text must not be blank" }
    }

    enum class Status { PENDING, DONE, SKIPPED }

    /** Ready to be sent: due, still open, and not yet announced. */
    fun isDue(now: Instant): Boolean =
        status == Status.PENDING && now >= remindAt && notifiedAt == null

    /** Announced [threshold] ago and still not confirmed - the client is slipping. */
    fun isStalled(now: Instant, threshold: Duration): Boolean {
        val notified = notifiedAt ?: return false
        return status == Status.PENDING && now - notified > threshold
    }
}

/** What the intake and every checkpoint produce. */
data class ActionDraft(
    val text: String,
    val remindAt: Instant,
    /** true if a specific time was given (individual delivery); false = 09:00 digest. */
    val timed: Boolean = false,
    /** A payment reminder - the digest/dispatch render it with 💰 Получил. */
    val isPayment: Boolean = false,
)

/**
 * An action together with the client it belongs to.
 *
 * Exists so that rendering a digest of N reminders takes ONE query instead of
 * one query plus N lookups for the client name - the N+1 problem, which is the
 * only performance mistake at this data size that a human would actually feel.
 */
data class ActionWithClient(
    val action: Action,
    val caseId: CaseId,
    val clientName: String,
    val country: String,
)
