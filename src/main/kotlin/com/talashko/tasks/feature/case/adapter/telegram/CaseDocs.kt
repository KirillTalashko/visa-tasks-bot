package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.model.DocumentDraft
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
 * `/docs <фамилия | код>`: the document checklist as a live board. Intake captures
 * the documents once; after that there was no way to tick one off as it arrives or
 * to add one that surfaced later. This is that missing surface.
 *
 * Shape mirrors [CaseEdit]: a find-flow resolves the case (surname or code) and
 * shows a menu of toggle buttons (one per document) plus an add button. A toggle is
 * a one-shot callback that flips `received` and re-renders; adding is a one-step dialog.
 *
 * Documents are addressed by a stable name-derived token ([documentToken]), never
 * by list position: a menu message stays tappable forever, and adding a document
 * reorders a name-sorted list, so a positional index in a stale button would
 * silently toggle the wrong document. The token is the same whatever else was
 * added or ticked. See [documentToken] for why the raw name cannot go in directly.
 */
class CaseDocs(
    private val cases: CaseRepository,
    private val view: CaseView,
) {
    /** `/docs Иванов` / `/docs UK-0264` -> the checklist; a bare `/docs` asks first. */
    fun findFlow(): ConversationFlow = FindFlow(
        command = "docs",
        help = "документы кейса: /docs <фамилия | код>",
        prompt = "Чьи документы? Фамилия или код кейса (UK-0264).",
        resolve = ::resolveDocs,
    ).flow()

    fun addFlow(): ConversationFlow = ConversationFlow(
        id = "docs-add",
        trigger = ConversationFlow.Trigger.ByCallback("doc:add"),
        onStart = ::startAdd,
        steps = listOf(nameStep()),
        onComplete = { key, answers -> OutgoingMessage(finishAdd(key, answers)) },
    )

    fun callbacks(): List<CallbackHandler> = listOf(
        CallbackHandler("doc:menu") { openMenu(it) },
        CallbackHandler("doc:toggle") { toggle(it) },
    )

    // --- /docs find-flow --------------------------------------------------

    private suspend fun resolveDocs(query: String): OutgoingMessage {
        cases.findByCode(query)?.let { return menu(it.id) }

        val found = cases.search(query)
        return when {
            found.isEmpty() -> OutgoingMessage("Никого не нашёл по «$query». /list — все активные.")
            found.size == 1 -> menu(found.single().id)
            else -> {
                val shown = found.take(MAX_MATCHES)
                val list = view.docsPickList("Чьи документы по «$query»:", shown)
                if (found.size > shown.size) {
                    list.copy(text = list.text + "\nПоказаны первые ${shown.size} из ${found.size} — уточни фамилию.")
                } else {
                    list
                }
            }
        }
    }

    /** Renders the document menu for a case, documents sorted by name (stable index order). */
    private suspend fun menu(caseId: CaseId): OutgoingMessage {
        val case = cases.findById(caseId) ?: return OutgoingMessage("Кейс не найден.")
        return view.docsMenu(case, cases.documentsOf(caseId).sortedBy { it.name })
    }

    private suspend fun openMenu(ctx: CallbackContext): OutgoingMessage {
        val caseId = ctx.params.getOrNull(0)?.toLongOrNull()?.let(::CaseId)
            ?: return OutgoingMessage("Не понял кейс.")
        return menu(caseId)
    }

    private suspend fun toggle(ctx: CallbackContext): OutgoingMessage {
        val caseId = ctx.params.getOrNull(0)?.toLongOrNull()?.let(::CaseId)
            ?: return OutgoingMessage("Не понял кейс.")
        val token = ctx.params.getOrNull(1)
            ?: return OutgoingMessage("Не понял документ.")

        // Resolve by the stable token, so a tap on a stale menu still finds the
        // document it named even after the list changed.
        val doc = cases.documentsOf(caseId).firstOrNull { documentToken(it.name) == token }
            ?: return OutgoingMessage("Документ не найден.")
        cases.putDocument(caseId, DocumentDraft(doc.name, received = !doc.received))
        return menu(caseId)
    }

    // --- add-document dialog ----------------------------------------------

    private suspend fun startAdd(param: String): StartResult {
        val caseId = param.toLongOrNull()?.let(::CaseId) ?: return StartResult.Abort("Не понял кейс.")
        val case = cases.findById(caseId) ?: return StartResult.Abort("Кейс не найден.")
        return StartResult.Proceed(
            subjectId = "doc:add:${caseId.value}",
            seed = mapOf("case_id" to caseId.value.toString(), "client" to case.clientName),
        )
    }

    private fun nameStep() = Step(
        key = "name",
        prompt = { a -> "${a["client"]}: название документа?" },
        validate = { input ->
            val value = input.trim()
            if (value.isEmpty()) Validation.Reject("Нужно название. Впишите документ или /cancel.")
            else Validation.Accept(value)
        },
    )

    private suspend fun finishAdd(key: ConversationKey, a: Answers): String {
        val caseId = a.getValue("case_id").toLong().let(::CaseId)
        val name = a.getValue("name")
        // An exact upsert would silently un-tick an already-received document of
        // the same name, so guard instead of overwrite.
        if (cases.documentsOf(caseId).any { it.name.equals(name, ignoreCase = true) }) {
            return "«$name» уже в списке. /docs — открыть."
        }
        cases.putDocument(caseId, DocumentDraft(name, received = false))
        return "Добавил документ: $name (⬜ не получен). /docs — отметить, когда придёт."
    }

    private companion object {
        const val MAX_MATCHES = 10
    }
}
