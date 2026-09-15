package com.talashko.tasks.feature.case.model

import kotlin.time.Instant

@JvmInline
value class ClientId(val value: Long) {
    override fun toString(): String = value.toString()
}

/**
 * A person the operator works with. One client has many [Case]s - their whole
 * visa history hangs off this card.
 *
 * Every field except [fullName] is free text and optional; the intake stores "-"
 * as empty, exactly like the case questionnaire. Dates are kept as text too
 * (they are shown, not computed on) - the one date the analytics reads,
 * [lastContactDate], is normalized when it is written, not here.
 */
data class Client(
    val id: ClientId,
    /** Human-readable code, e.g. "CL-0001". Derived from [id]. */
    val code: String,
    val fullName: String,
    val telegram: String,
    val telegramId: String,
    val phone: String,
    val email: String,
    val citizenship: String,
    /** Country of residence. */
    val residence: String,
    val birthDate: String,
    val firstContactDate: String,
    /** Last time we talked; auto-refreshed when a case of this client closes. */
    val lastContactDate: String,
    val source: String,
    val referredBy: String,
    val familyId: String,
    val comment: String,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    init {
        require(fullName.isNotBlank()) { "client full name must not be blank" }
    }
}

/** What the /client questionnaire collects, before the client gets an id and code. */
data class ClientDraft(
    val fullName: String,
    val telegram: String = "",
    val telegramId: String = "",
    val phone: String = "",
    val email: String = "",
    val citizenship: String = "",
    val residence: String = "",
    val birthDate: String = "",
    val firstContactDate: String = "",
    val lastContactDate: String = "",
    val source: String = "",
    val referredBy: String = "",
    val familyId: String = "",
    val comment: String = "",
)
