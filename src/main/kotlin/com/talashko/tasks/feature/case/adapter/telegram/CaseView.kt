package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionWithClient
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseCard
import com.talashko.tasks.feature.case.model.Document
import com.talashko.tasks.feature.case.reminderButtons
import com.talashko.tasks.shared.Button
import com.talashko.tasks.shared.OutgoingMessage
import kotlin.time.Instant

/**
 * Renders cases to the operator: a full card for the [Кейс] button and /case,
 * and the navigation lists behind /today, /week, /stalled and /list.
 *
 * This is an adapter, so it may build [OutgoingMessage]s with buttons. The
 * morning digest builds its own, near-identical keyboards inline instead of
 * calling in here - a use case must not depend on a telegram adapter, so the
 * small duplication buys the layering.
 */
class CaseView(private val dates: RussianDate) {

    /**
     * A schedule view (/today, /week): one line per reminder with the day it
     * fires, and a [✅ имя][⏰ имя] row to close or snooze it in place. An overdue
     * reminder shows its past date, which is the flag that it has slipped. Empty
     * list -> the [empty] line and no keyboard.
     */
    fun scheduleList(header: String, items: List<ActionWithClient>, empty: String): OutgoingMessage {
        if (items.isEmpty()) return OutgoingMessage(empty)
        val text = buildString {
            append(header)
            items.forEach { item ->
                append("\n• ${item.clientName} (${item.country}) — ${item.action.text}")
                append(" — ${dates.describe(item.action.remindAt, item.action.timed)}")
            }
        }
        val keyboard = items.map { item ->
            val who = shortName(item.clientName)
            reminderButtons(item, normalDone = who, normalSnooze = who)
        }
        return OutgoingMessage(text, keyboard)
    }

    /**
     * The "без движения" view (/stalled): reminders that went out and were never
     * acted on, oldest first, each with a [📁 имя] to open its case. The same
     * shape the morning digest uses for its stalled block. [now] is passed in so
     * the "N дн." age is computed against the caller's clock, not a wall clock.
     */
    fun stalledList(header: String, items: List<ActionWithClient>, empty: String, now: Instant): OutgoingMessage {
        if (items.isEmpty()) return OutgoingMessage(empty)
        val text = buildString {
            append(header)
            items.forEach { item ->
                val days = (now - (item.action.notifiedAt ?: now)).inWholeDays
                append("\n• ${item.clientName} (${item.country}) — ${item.action.text} ($days дн.)")
            }
        }
        val keyboard = items.map { item ->
            listOf(Button("📁 ${shortName(item.clientName)}", "case:open:${item.caseId.value}"))
        }
        return OutgoingMessage(text, keyboard)
    }

    /**
     * The active-case list (/list) and the disambiguation list when /case matches
     * several people: one line per case, each with a [📁 имя] to open it.
     */
    fun caseList(header: String, cases: List<Case>, empty: String): OutgoingMessage {
        if (cases.isEmpty()) return OutgoingMessage(empty)
        val text = buildString {
            append(header)
            cases.forEach { c ->
                append("\n• ${c.clientName} (${c.country})")
            }
        }
        val keyboard = cases.map { c -> listOf(Button("📁 ${shortName(c.clientName)}", "case:open:${c.id.value}")) }
        return OutgoingMessage(text, keyboard)
    }

    /**
     * The /edit menu for one case: its editable fields and a button per field
     * (each starts an edit dialog), plus a one-tap toggle for the paid flag. The
     * paid flag is set once at intake and otherwise has no way to change - this is
     * where "клиент оплатил позже" gets recorded.
     */
    fun editMenu(case: Case): OutgoingMessage {
        val text = buildString {
            appendLine("✏️ ${case.clientName} (${case.country})")
            appendLine("Поездка: ${orDash(case.tripDates)}")
            appendLine("Подача: ${orDash(case.submissionDate)}")
            appendLine("Этап: ${orDash(case.stage)}")
            append("Оплата: ${if (case.paid) "оплачено" else "не оплачено"}")
        }
        val id = case.id.value
        val paidButton =
            if (case.paid) Button("↩️ Снять отметку оплаты", "edit:paid:$id")
            else Button("💰 Отметить оплаченным", "edit:paid:$id")
        val keyboard = listOf(
            listOf(Button("✏️ Поездка", "edit:set:trip:$id"), Button("✏️ Подача", "edit:set:submission:$id")),
            listOf(Button("✏️ Этап", "edit:set:stage:$id")),
            listOf(paidButton),
        )
        return OutgoingMessage(text, keyboard)
    }

    /** The disambiguation list for /edit: one [✏️ имя] per match, opening its edit menu. */
    fun editPickList(header: String, cases: List<Case>): OutgoingMessage = pickList(header, cases, "edit:menu", "✏️")

    /** The disambiguation list for /docs: one [📄 имя] per match, opening its document menu. */
    fun docsPickList(header: String, cases: List<Case>): OutgoingMessage = pickList(header, cases, "doc:menu", "📄")

    /**
     * The /docs menu for one case: a toggle button per document (tap to flip
     * received) and an "add" button. Documents are addressed by a stable
     * name-derived token ([documentToken]), NOT by list position, so a button in
     * a scrolled-up menu still toggles its own document after the list has been
     * added to or reordered. The [documents] order here is purely cosmetic.
     */
    fun docsMenu(case: Case, documents: List<Document>): OutgoingMessage {
        val text = buildString {
            appendLine("📄 ${case.clientName} (${case.country}) — документы")
            if (documents.isEmpty()) append("Пока пусто — добавь первый документ.")
            else documents.forEach { appendLine(documentLine(it)) }
        }.trimEnd()
        val id = case.id.value
        val keyboard = buildList {
            documents.forEach { d ->
                add(listOf(Button("${if (d.received) "✅" else "⬜"} ${d.name}", "doc:toggle:$id:${documentToken(d.name)}")))
            }
            add(listOf(Button("➕ Добавить документ", "doc:add:$id")))
        }
        return OutgoingMessage(text, keyboard)
    }

    /** One [emoji имя] button per case, each firing `<callbackPrefix>:<caseId>`. */
    private fun pickList(header: String, cases: List<Case>, callbackPrefix: String, emoji: String): OutgoingMessage {
        val text = buildString {
            append(header)
            cases.forEach { c -> append("\n• ${c.clientName} (${c.country})") }
        }
        val keyboard = cases.map { c -> listOf(Button("$emoji ${shortName(c.clientName)}", "$callbackPrefix:${c.id.value}")) }
        return OutgoingMessage(text, keyboard)
    }

    /**
     * The card as /case and [Кейс] answer it: the [card] text plus one
     * [✏️ Действие][🕒 Время] row per open action, so a typo in the action text or
     * a wrong reminder time is fixed right from the card. With several open
     * actions the rows are labeled by the action's text instead, to tell them
     * apart. A closed case usually still shows one row: its final "отзыв / фото
     * визы" (or "получить оплату") reminder stays PENDING by design, and moving or
     * rewording THAT is exactly as legitimate as on an active case.
     */
    fun cardMessage(card: CaseCard): OutgoingMessage {
        val open = card.actions.filter { it.status == Action.Status.PENDING }
        val keyboard = open.map { a ->
            val what = if (open.size == 1) "Действие" else shortAction(a.text)
            val whenLabel = if (open.size == 1) "Время" else shortAction(a.text)
            listOf(
                Button("✏️ $what", "act:text:${a.id.value}"),
                Button("🕒 $whenLabel", "act:time:${a.id.value}"),
            )
        }
        return OutgoingMessage(card(card), keyboard)
    }

    fun card(card: CaseCard): String = buildString {
        val c = card.case
        appendLine("📁 ${c.clientName} (${c.country})")
        appendLine(statusLine(c))
        if (c.tripDates.isNotBlank() || c.submissionDate.isNotBlank()) {
            appendLine("Поездка: ${orDash(c.tripDates)} · подача: ${orDash(c.submissionDate)}")
        }
        // "Этап" is a MANUAL label now (set via /edit), shown only when the owner
        // filled it. Intake no longer sets it, so it cannot drift the way it did
        // when it was a frozen questionnaire snapshot - an empty stage stays hidden.
        if (c.stage.isNotBlank()) appendLine("Этап: ${c.stage}")

        if (card.documents.isNotEmpty()) {
            appendLine()
            appendLine("Документы:")
            card.documents.forEach { appendLine(documentLine(it)) }
        }

        val open = card.actions.filter { it.status == Action.Status.PENDING }
        val past = card.actions.filter { it.status != Action.Status.PENDING }
        if (open.isNotEmpty()) {
            appendLine()
            appendLine("Открытые действия:")
            open.forEach { appendLine(actionLine(it)) }
        }
        if (past.isNotEmpty()) {
            appendLine()
            appendLine("История:")
            past.forEach { appendLine(actionLine(it)) }
        }
    }.trimEnd()

    private fun statusLine(c: Case): String {
        val status = when (c.status) {
            Case.Status.ACTIVE -> "активен"
            Case.Status.CLOSED -> when (c.outcome) {
                Case.Outcome.APPROVED -> "закрыт — виза дали ✅"
                Case.Outcome.REFUSED -> "закрыт — отказ ❌"
                null -> "закрыт"
            }
        }
        val paid = if (c.paid) "оплачено" else "не оплачено"
        return "$status · $paid"
    }

    private fun documentLine(d: Document): String = "${if (d.received) "✅" else "⬜"} ${d.name}"

    private fun actionLine(a: Action): String {
        val icon = when (a.status) {
            Action.Status.PENDING -> "⬜"
            Action.Status.DONE -> "✅"
            Action.Status.SKIPPED -> "⏭"
        }
        val timing = if (a.status == Action.Status.PENDING) " — напомню ${dates.format(a.remindAt)}" else ""
        return "$icon ${a.text}$timing"
    }

    private fun orDash(value: String): String = value.ifBlank { "—" }

    private companion object {
        /** First word of the name, so a button label stays short: "✅ Кирилл". */
        fun shortName(clientName: String): String =
            clientName.trim().substringBefore(' ').ifEmpty { clientName }

        /** The action's text cut to a button-sized label: "уточнить оплату" -> "уточнить опла…". */
        fun shortAction(text: String): String =
            if (text.length <= 14) text else text.take(14) + "…"
    }
}
