package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.DocumentDraft
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.platform.conversation.Answers
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.Step
import com.talashko.tasks.platform.conversation.Validation
import kotlin.time.Instant

/**
 * The /new questionnaire, text-only (feature-case.md sections 6, 10.2).
 *
 * Every answer is plain text; the paid and confirm steps accept "да"/"нет"
 * rather than buttons, which arrive with the inline-keyboard stage. The flow
 * ends with a summary the owner confirms, because an opening typo across ten
 * questions is likelier than not and a wrong row is harder to fix than to not
 * create.
 */
class IntakeFlow(
    private val cases: CaseRepository,
    private val dates: RussianDate,
) {
    fun flow(): ConversationFlow = ConversationFlow(
        id = "intake",
        trigger = ConversationFlow.Trigger.ByCommand("new"),
        help = "новый кейс (анкета)",
        steps = listOf(
            required("client_name", "Имя и фамилия клиента?"),
            required("country", "Страна?"),
            free("trip_dates", "Даты поездки? (как есть, например «декабрь 2026»)"),
            yesNo("paid", "Оплачено? (да / нет)"),
            free("docs_received", "Какие документы уже получены? (через запятую, «-» если никакие)"),
            free("docs_missing", "Каких документов не хватает? (через запятую, «-» если никаких)"),
            free("submission_date", "Дата подачи? (как есть, можно «не известно»)"),
            required("next_action", "Первое действие — что нужно сделать?"),
            reminder("remind_at", "Когда напомнить? («20.09», «20 сентября», «+3»). Со временем: «20.09 15:30»."),
            confirm("confirm"),
        ),
        onComplete = ::create,
    )

    // --- steps ------------------------------------------------------------

    private fun required(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        validate = { input ->
            val value = input.trim()
            if (value.isEmpty()) Validation.Reject("Нужен непустой ответ. $question")
            else Validation.Accept(value)
        },
    )

    /**
     * Accepts anything, including blank (stored as "" - the schema default).
     * A lone "-" is the user's "skip" and is normalized to empty here, so every
     * downstream reader sees one representation of "nothing".
     */
    private fun free(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        validate = { Validation.Accept(cleanDash(it)) },
    )

    private fun yesNo(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        validate = { input ->
            when (asBool(input)) {
                true -> Validation.Accept("yes")
                false -> Validation.Accept("no")
                null -> Validation.Reject("Ответьте да или нет. $question")
            }
        },
    )

    /** Parses the date immediately, so a bad date is caught here, not at save. */
    private fun reminder(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        validate = { input ->
            when (val parsed = dates.parseReminder(input)) {
                is RussianDate.Parsed.Ok -> Validation.Accept(encodeRemind(parsed.remindAt, parsed.timed))
                is RussianDate.Parsed.Error -> Validation.Reject(parsed.message)
            }
        },
    )

    private fun confirm(key: String) = Step(
        key = key,
        prompt = ::summary,
        validate = { input ->
            when (asBool(input)) {
                true -> Validation.Accept("yes")
                false -> Validation.Cancel("Отменено, кейс не создан. /new — начать заново.")
                null -> Validation.Reject("Сохранить кейс? Ответьте да или нет.")
            }
        },
    )

    // --- rendering & persistence -----------------------------------------

    private fun summary(a: Answers): String {
        val (remindAt, timed) = decodeRemind(a.getValue("remind_at"))
        return buildString {
            appendLine("Проверьте:")
            appendLine("Клиент: ${a["client_name"]}")
            appendLine("Страна: ${a["country"]}")
            appendLine("Даты поездки: ${orDash(a["trip_dates"])}")
            appendLine("Оплата: ${if (a["paid"] == "yes") "да" else "нет"}")
            appendLine("Документы есть: ${docsLine(a["docs_received"])}")
            appendLine("Не хватает: ${docsLine(a["docs_missing"])}")
            appendLine("Подача: ${orDash(a["submission_date"])}")
            appendLine("Действие: ${a["next_action"]}")
            appendLine("Напомнить: ${dates.describe(remindAt, timed)}")
            append("\nСохранить? (да / нет)")
        }
    }

    private suspend fun create(key: ConversationKey, a: Answers): String {
        val (remindAt, timed) = decodeRemind(a.getValue("remind_at"))
        val documents =
            splitDocs(a["docs_received"]).map { DocumentDraft(it, received = true) } +
                splitDocs(a["docs_missing"]).map { DocumentDraft(it, received = false) }
        val paid = a["paid"] == "yes"
        val firstAction = ActionDraft(a.getValue("next_action"), remindAt, timed)

        // feature-case.md section 6: an unpaid case must spawn its own follow-up,
        // or the paid flag never triggers anything and is dead weight. Both
        // actions go into create()'s single transaction, so the unpaid path is
        // as all-or-nothing as the paid one - no half-created case to duplicate.
        val actions = buildList {
            add(firstAction)
            if (!paid) add(ActionDraft("уточнить оплату", dates.reminderInDays(2)))
        }

        // Free-text answers are already dash-cleaned by the free() step.
        val draft = CaseDraft(
            clientName = a.getValue("client_name"),
            country = a.getValue("country"),
            tripDates = a["trip_dates"].orEmpty(),
            paid = paid,
            // stage intentionally left at its default "": the case's progress
            // lives in the action chain, not in a frozen intake snapshot.
            submissionDate = a["submission_date"].orEmpty(),
            documents = documents,
            initialActions = actions,
        )
        val case = cases.create(draft)

        val extra = if (!paid) "\nОплата не отмечена — добавил «уточнить оплату» на послезавтра." else ""
        return "✅ Кейс создан: ${case.clientName} (${case.country}).\n" +
            "Действие «${firstAction.text}», напомню ${dates.describe(remindAt, timed)}.$extra"
    }

    private companion object {
        val YES = setOf("да", "д", "ага", "yes", "y", "+")
        val NO = setOf("нет", "н", "no", "n", "-")

        fun asBool(input: String): Boolean? = when (input.trim().lowercase()) {
            in YES -> true
            in NO -> false
            else -> null
        }

        fun splitDocs(raw: String?): List<String> =
            raw.orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() && it != "-" }

        /** A lone "-" is the user's "skip"; store it as empty. */
        fun cleanDash(raw: String?): String = raw.orEmpty().trim().let { if (it == "-") "" else it }

        fun orDash(value: String?): String = value?.takeIf { it.isNotBlank() } ?: "—"

        fun docsLine(raw: String?): String = splitDocs(raw).joinToString(", ").ifEmpty { "—" }
    }
}
