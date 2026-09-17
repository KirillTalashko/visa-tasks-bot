package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.platform.CallbackContext
import com.talashko.tasks.platform.CallbackHandler
import com.talashko.tasks.platform.conversation.Answers
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.StartResult
import com.talashko.tasks.platform.conversation.Step
import com.talashko.tasks.platform.conversation.Validation
import com.talashko.tasks.shared.OutgoingMessage

/**
 * `/edit <фамилия | код>`: fix a case's free-text fields (поездка, подача, этап)
 * after intake, and toggle the paid flag. Intake captures each field once; without
 * /edit a later change - the client finally paid, the trip moved, the stage
 * advanced - has nowhere to go.
 *
 * Shape: a find-flow resolves the case (surname or code) and shows an edit menu of
 * buttons. A field button opens a one-step dialog for the new value (a ByCallback
 * flow, so the subject travels in the button and two edits never cross). The paid
 * button is a one-shot toggle that re-renders the menu with the flag flipped.
 */
class CaseEdit(
    private val cases: CaseRepository,
    private val view: CaseView,
) {
    /** `/edit Иванов` / `/edit UK-0264` -> the edit menu; a bare `/edit` asks first. */
    fun findFlow(): ConversationFlow = FindFlow(
        command = "edit",
        help = "изменить кейс: /edit <фамилия | код>",
        prompt = "Кого редактируем? Фамилия или код кейса (UK-0264).",
        resolve = ::resolveEdit,
    ).flow()

    fun setFlow(): ConversationFlow = ConversationFlow(
        id = "edit",
        trigger = ConversationFlow.Trigger.ByCallback("edit:set"),
        onStart = ::startEdit,
        steps = listOf(valueStep()),
        onComplete = { key, answers -> OutgoingMessage(finishEdit(key, answers)) },
    )

    fun callbacks(): List<CallbackHandler> = listOf(
        CallbackHandler("edit:menu") { openMenu(it) },
        CallbackHandler("edit:paid") { togglePaid(it) },
    )

    // --- /edit find-flow --------------------------------------------------

    private suspend fun resolveEdit(query: String): OutgoingMessage {
        cases.findByCode(query)?.let { return view.editMenu(it) }

        val found = cases.search(query)
        return when {
            found.isEmpty() -> OutgoingMessage("Никого не нашёл по «$query». /list — все активные.")
            found.size == 1 -> view.editMenu(found.single())
            else -> {
                val shown = found.take(MAX_MATCHES)
                val list = view.editPickList("Кого редактируем по «$query»:", shown)
                if (found.size > shown.size) {
                    list.copy(text = list.text + "\nПоказаны первые ${shown.size} из ${found.size} — уточни фамилию.")
                } else {
                    list
                }
            }
        }
    }

    private suspend fun openMenu(ctx: CallbackContext): OutgoingMessage {
        val case = ctx.params.getOrNull(0)?.toLongOrNull()?.let(::CaseId)?.let { cases.findById(it) }
            ?: return OutgoingMessage("Кейс не найден.")
        return view.editMenu(case)
    }

    private suspend fun togglePaid(ctx: CallbackContext): OutgoingMessage {
        val caseId = ctx.params.getOrNull(0)?.toLongOrNull()?.let(::CaseId)
            ?: return OutgoingMessage("Не понял кейс.")
        val case = cases.findById(caseId) ?: return OutgoingMessage("Кейс не найден.")
        cases.setPaid(caseId, !case.paid)
        return view.editMenu(cases.findById(caseId)!!)
    }

    // --- edit-value dialog ------------------------------------------------

    private suspend fun startEdit(param: String): StartResult {
        // param is "<field>:<caseId>", e.g. "submission:42".
        val field = param.substringBefore(":", "")
        val caseId = param.substringAfter(":", "").toLongOrNull()?.let(::CaseId)
        if (field !in FIELDS || caseId == null) return StartResult.Abort("Не понял, что редактировать.")
        val case = cases.findById(caseId) ?: return StartResult.Abort("Кейс не найден.")
        return StartResult.Proceed(
            subjectId = "edit:${caseId.value}:$field",
            seed = mapOf("field" to field, "case_id" to caseId.value.toString(), "client" to case.clientName),
        )
    }

    private fun valueStep() = Step(
        key = "value",
        prompt = { a -> "${a["client"]}: новое значение поля «${label(a.getValue("field"))}»? («-» очистить)" },
        // Free text; a lone "-" clears the field. No keyboard - the owner types it.
        validate = { input -> Validation.Accept(input.trim().let { if (it == "-") "" else it }) },
    )

    private suspend fun finishEdit(key: ConversationKey, a: Answers): String {
        val field = a.getValue("field")
        val caseId = a.getValue("case_id").toLong().let(::CaseId)
        val value = a.getValue("value")
        val ok = when (field) {
            "trip" -> cases.setTripDates(caseId, value)
            "submission" -> cases.setSubmissionDate(caseId, value)
            "stage" -> cases.setStage(caseId, value)
            else -> false
        }
        return if (ok) "Обновил «${label(field)}»: ${value.ifBlank { "—" }}."
        else "Не удалось обновить — кейс не найден."
    }

    private companion object {
        const val MAX_MATCHES = 10
        val FIELDS = setOf("trip", "submission", "stage")

        fun label(field: String): String = when (field) {
            "trip" -> "поездка"
            "submission" -> "подача"
            "stage" -> "этап"
            else -> field
        }
    }
}
