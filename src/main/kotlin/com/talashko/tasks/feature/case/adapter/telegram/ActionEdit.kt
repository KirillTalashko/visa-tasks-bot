package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionId
import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.platform.conversation.Answers
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.StartResult
import com.talashko.tasks.platform.conversation.Step
import com.talashko.tasks.platform.conversation.Validation
import com.talashko.tasks.shared.OutgoingMessage

/**
 * Editing a pending action from the case card: the [✏️ Действие] button rewrites
 * its text, [🕒 Время] moves its reminder - each one independently, so a typo is
 * fixed without touching the time and vice versa. Mirrors [ClientEdit]: the
 * action id travels in the button, a one-step dialog takes the new value, and the
 * card is re-rendered (buttons included) so the fix is visible at once.
 *
 * The time edit honors an explicit "HH:MM" ([CaseRepository.rescheduleAction]
 * takes the timed flag), unlike a snooze which always lands back in the 09:00
 * digest - this is the one place a reminder's time of day can be changed.
 */
class ActionEdit(
    private val cases: CaseRepository,
    private val dates: RussianDate,
    private val view: CaseView,
) {
    fun textFlow(): ConversationFlow = ConversationFlow(
        id = "action-text",
        trigger = ConversationFlow.Trigger.ByCallback("act:text"),
        onStart = { param -> start(param, "act:text") },
        steps = listOf(textStep()),
        onComplete = ::finishText,
    )

    fun timeFlow(): ConversationFlow = ConversationFlow(
        id = "action-time",
        trigger = ConversationFlow.Trigger.ByCallback("act:time"),
        onStart = { param -> start(param, "act:time") },
        steps = listOf(timeStep()),
        onComplete = ::finishTime,
    )

    /** Shared stale-button guard: both edits refuse an action that is no longer PENDING. */
    private suspend fun start(param: String, prefix: String): StartResult {
        val actionId = param.toLongOrNull()?.let(::ActionId)
            ?: return StartResult.Abort("Не понял действие.")
        val action = cases.findAction(actionId)
            ?: return StartResult.Abort("Действие не найдено.")
        if (action.status != Action.Status.PENDING) {
            return StartResult.Abort("Это действие уже закрыто.")
        }
        return StartResult.Proceed(
            // Keyed by (edit kind, action): the text and time edits of one action
            // are independent dialogs, and neither clashes with its checkpoint
            // ("act:<id>").
            subjectId = "$prefix:${actionId.value}",
            seed = mapOf(
                "action_id" to actionId.value.toString(),
                "case_id" to action.caseId.value.toString(),
                "text" to action.text,
            ),
        )
    }

    private fun textStep() = Step(
        key = "value",
        prompt = { a -> "Новый текст действия? (сейчас: «${a["text"]}»)" },
        validate = { input ->
            val value = input.trim()
            if (value.isEmpty()) Validation.Reject("Нужен непустой текст действия.") else Validation.Accept(value)
        },
    )

    private fun timeStep() = Step(
        key = "value",
        prompt = { a -> "«${a["text"]}» — когда напомнить? («20.09», «+3», со временем: «20.09 15:30»)" },
        validate = { input ->
            when (val parsed = dates.parseReminder(input)) {
                is RussianDate.Parsed.Ok -> Validation.Accept(encodeRemind(parsed.remindAt, parsed.timed))
                is RussianDate.Parsed.Error -> Validation.Reject(parsed.message)
            }
        },
    )

    private suspend fun finishText(key: ConversationKey, a: Answers): OutgoingMessage {
        val text = a.getValue("value")
        val ok = cases.setActionText(ActionId(a.getValue("action_id").toLong()), text)
        val note = if (ok) "✅ Действие: «${clip(text)}»" else "⚠️ Это действие уже закрыто."
        return cardWith(note, a)
    }

    private suspend fun finishTime(key: ConversationKey, a: Answers): OutgoingMessage {
        val (remindAt, timed) = decodeRemind(a.getValue("value"))
        val ok = cases.rescheduleAction(ActionId(a.getValue("action_id").toLong()), remindAt, timed)
        val note =
            if (ok) "✅ «${clip(a.getValue("text"))}» — напомню ${dates.describe(remindAt, timed)}."
            else "⚠️ Это действие уже закрыто."
        return cardWith(note, a)
    }

    /** The note on top of the freshly re-read card, edit buttons included. */
    private suspend fun cardWith(note: String, a: Answers): OutgoingMessage {
        val card = cases.card(CaseId(a.getValue("case_id").toLong())) ?: return OutgoingMessage(note)
        val message = view.cardMessage(card)
        return message.copy(text = "$note\n\n${message.text}")
    }
}
