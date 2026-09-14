package com.talashko.tasks.feature.case.model

import kotlin.time.Instant

@JvmInline
value class CaseId(val value: Long) {
    override fun toString(): String = value.toString()
}

/**
 * A visa case: one client, one country, one trip.
 *
 * Note what is NOT here: an owner. This bot serves exactly one person, so
 * every case belongs to them by definition. Storing OWNER_CHAT_ID on each row
 * would make the id look like data when it is really deployment configuration.
 */
data class Case(
    val id: CaseId,
    val clientName: String,
    val country: String,
    /** Free text on purpose: "декабрь 2026", "не известно". No logic reads it. */
    val tripDates: String,
    val paid: Boolean,
    val stage: String,
    /** Free text, same reasoning as [tripDates]. */
    val submissionDate: String,
    val status: Status,
    val outcome: Outcome?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    init {
        // Mirrors the CHECK constraint in the schema. The database is the last
        // line of defence, not the first: failing here points at the code that
        // built the object rather than at a SQL error two layers down.
        require(outcome == null || status == Status.CLOSED) {
            "outcome=$outcome requires status=CLOSED, got $status"
        }
        require(clientName.isNotBlank()) { "clientName must not be blank" }
    }

    enum class Status { ACTIVE, CLOSED }

    /** Only set once the embassy has answered. A closed case may have none: cancelled. */
    enum class Outcome { APPROVED, REFUSED }
}

/**
 * Everything the intake questionnaire collects, before the case gets an id.
 *
 * A draft rather than a `Case` with id = 0: a fake id that is briefly valid is
 * the kind of detail that later gets stored somewhere by accident.
 */
data class CaseDraft(
    val clientName: String,
    val country: String,
    val tripDates: String = "",
    val paid: Boolean = false,
    val stage: String = "",
    val submissionDate: String = "",
    val documents: List<DocumentDraft> = emptyList(),
    /**
     * The actions the case starts with - normally one, but intake adds a second
     * "уточнить оплату" when the case is unpaid. All of them are written inside
     * create()'s single transaction, so an unpaid case is as atomic as a paid
     * one: either the whole case with both actions lands, or nothing does.
     */
    val initialActions: List<ActionDraft> = emptyList(),
)

/** A case with everything hanging off it - what `/case <surname>` renders. */
data class CaseCard(
    val case: Case,
    val actions: List<Action>,
    val documents: List<Document>,
)
