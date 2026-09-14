package com.talashko.tasks.feature.case.model

/**
 * A document the client owes, or has already handed over.
 *
 * Identified by (case, name) rather than a surrogate id: "справка с работы"
 * appears once per case by definition, and the natural key removes a whole
 * class of duplicate rows.
 */
data class Document(
    val caseId: CaseId,
    val name: String,
    val received: Boolean,
) {
    init {
        require(name.isNotBlank()) { "document name must not be blank" }
    }
}

/** A document as collected by the intake questionnaire, before the case exists. */
data class DocumentDraft(
    val name: String,
    val received: Boolean,
)
