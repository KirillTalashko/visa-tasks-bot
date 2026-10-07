package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionId
import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.platform.CallbackContext
import com.talashko.tasks.platform.CallbackHandler
import com.talashko.tasks.platform.conversation.AnswerButton
import com.talashko.tasks.platform.conversation.Answers
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.StartResult
import com.talashko.tasks.platform.conversation.Step
import com.talashko.tasks.platform.conversation.Validation
import com.talashko.tasks.shared.OutgoingMessage

/**
 * The button reactions on a reminder other than [Готово] (that one opens the
 * checkpoint - see [CheckpointFlow]): [Отложить] and [Кейс].
 *
 * [Отложить] is a ByCallback FLOW, not a one-shot handler, because it asks a
 * question. A handler that prints "на сколько отложить?" can only ever be
 * answered by its own buttons: a typed "завтра" carries no subject, finds no open
 * dialog and dies in the router's "Не понимаю" - the bot asks something it cannot
 * hear the answer to. Every question the bot asks must own a dialog.
 */
class CaseCallbacks(
    private val cases: CaseRepository,
    private val dates: RussianDate,
    private val view: CaseView,
) {
    fun handlers(): List<CallbackHandler> = listOf(
        CallbackHandler("case:open") { open(it) },
    )

    fun snoozeFlow(): ConversationFlow = ConversationFlow(
        id = "action-snooze",
        trigger = ConversationFlow.Trigger.ByCallback("act:snooze"),
        onStart = ::startSnooze,
        steps = listOf(dateStep()),
        onComplete = { key, answers -> OutgoingMessage(finishSnooze(key, answers)) },
    )

    private suspend fun startSnooze(param: String): StartResult {
        // "42", or "42:7" from a reminder sent before this became a dialog - the
        // id is the part before the colon either way, so an old button still works
        // (it opens the question instead of snoozing silently).
        val actionId = param.substringBefore(":").toLongOrNull()?.let(::ActionId)
            ?: return StartResult.Abort("Не понял действие.")
        val action = cases.findAction(actionId) ?: return StartResult.Abort("Действие не найдено.")
        if (action.status != Action.Status.PENDING) return StartResult.Abort("Это действие уже закрыто.")
        return StartResult.Proceed(
            subjectId = "act:snooze:${actionId.value}",
            seed = mapOf("action_id" to actionId.value.toString(), "text" to action.text),
        )
    }

    private fun dateStep() = Step(
        key = "remind_at",
        prompt = { a ->
            "«${a["text"]}» — на когда отложить? Кнопкой, датой («завтра», «20.09», «+3») " +
                "или со временем («+0 18:00» — сегодня в 18:00)."
        },
        keyboard = {
            listOf(
                listOf(
                    AnswerButton("+3 дня", "+3"),
                    AnswerButton("+неделя", "+7"),
                    AnswerButton("+2 недели", "+14"),
                ),
            )
        },
        validate = { input ->
            when (val parsed = dates.parseReminder(input)) {
                is RussianDate.Parsed.Ok -> Validation.Accept(encodeRemind(parsed.remindAt, parsed.timed))
                is RussianDate.Parsed.Error -> Validation.Reject(parsed.message)
            }
        },
    )

    private suspend fun finishSnooze(key: ConversationKey, a: Answers): String {
        val actionId = ActionId(a.getValue("action_id").toLong())
        val (remindAt, timed) = decodeRemind(a.getValue("remind_at"))
        return if (cases.rescheduleAction(actionId, remindAt, timed)) {
            "⏰ Отложил: «${a.getValue("text")}» → ${dates.describe(remindAt, timed)}."
        } else {
            "Это действие уже закрыто."
        }
    }

    private suspend fun open(ctx: CallbackContext): OutgoingMessage {
        val caseId = ctx.params.getOrNull(0)?.toLongOrNull()?.let(::CaseId)
            ?: return OutgoingMessage("Не понял кейс.")
        val card = cases.card(caseId) ?: return OutgoingMessage("Кейс не найден.")
        return view.cardMessage(card)
    }
}
