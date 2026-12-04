package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.ClientId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.ClientRepository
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
 * Editing an already-created client: the ✏️ Редактировать button on the card opens
 * a menu of field buttons; a field button opens a one-step dialog for the new
 * value. Mirrors [CaseEdit] - the subject travels in the button, so two edits never
 * cross, and the editable fields come from the shared [CLIENT_FIELDS] list.
 *
 * After a change the edit menu is re-rendered with the new value, so the operator
 * can fix several fields in a row without reopening it.
 */
class ClientEdit(
    private val clients: ClientRepository,
    private val cases: CaseRepository,
    private val view: ClientView,
) {
    fun setFlow(): ConversationFlow = ConversationFlow(
        id = "client-edit",
        trigger = ConversationFlow.Trigger.ByCallback("client:set"),
        onStart = ::startEdit,
        steps = listOf(valueStep()),
        onComplete = ::finishEdit,
    )

    fun callbacks(): List<CallbackHandler> = listOf(
        CallbackHandler("client:edit") { openMenu(it) },
    )

    private suspend fun openMenu(ctx: CallbackContext): OutgoingMessage {
        val client = ctx.params.getOrNull(0)?.toLongOrNull()?.let(::ClientId)?.let { clients.findById(it) }
            ?: return OutgoingMessage("Клиент не найден.")
        return view.editMenu(client)
    }

    private suspend fun startEdit(param: String): StartResult {
        // param is "<field>:<clientId>", e.g. "phone:7". Field keys carry no colon.
        val field = param.substringBefore(":", "")
        val clientId = param.substringAfter(":", "").toLongOrNull()?.let(::ClientId)
        val meta = CLIENT_FIELD_BY_KEY[field]
        if (meta == null || clientId == null) return StartResult.Abort("Не понял, что редактировать.")
        val client = clients.findById(clientId) ?: return StartResult.Abort("Клиент не найден.")
        return StartResult.Proceed(
            subjectId = "client:set:${clientId.value}:$field",
            seed = mapOf("field" to field, "client_id" to clientId.value.toString(), "label" to meta.label),
        )
    }

    private fun valueStep() = Step(
        key = "value",
        prompt = { a -> "«${a["label"]}» — новое значение? («-» очистить)" },
        // Free text; a lone "-" clears the field (full_name refuses blank at save).
        validate = { input -> Validation.Accept(input.trim().let { if (it == "-") "" else it }) },
    )

    private suspend fun finishEdit(key: ConversationKey, a: Answers): OutgoingMessage {
        val field = a.getValue("field")
        val clientId = ClientId(a.getValue("client_id").toLong())
        val label = a.getValue("label")
        // Family ID is normalized exactly as the intake does ("FAM-3"/"3" -> "FAM-0003",
        // "новая" -> the next code), so editing can't split one family into two codes.
        val value = a.getValue("value").let { if (field == "family_id") FamilyCode.resolve(it, clients) else it }

        val ok = clients.setField(clientId, field, value)
        val client = clients.findById(clientId) ?: return OutgoingMessage("Клиент не найден.")
        // A client stores its name denormalized on every case; a rename must reach
        // those copies or case search / the digest / the Cases sheet keep the old name.
        if (ok && field == "full_name") cases.setClientName(clientId, client.fullName)
        val note = when {
            ok -> "✅ Обновил «$label»: ${clip(value).ifBlank { "—" }}"
            field == "full_name" -> "⚠️ Имя нельзя оставить пустым."
            else -> "⚠️ Не удалось обновить."
        }
        return view.editMenu(client, note)
    }
}
