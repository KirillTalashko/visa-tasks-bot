package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionId
import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.platform.CallbackContext
import com.talashko.tasks.platform.CallbackHandler
import com.talashko.tasks.shared.Button
import com.talashko.tasks.shared.OutgoingMessage

/**
 * The one-shot button reactions on a reminder: [Отложить] and [Кейс]. [Готово]
 * is not here - it opens the multi-step checkpoint, so it is a ByCallback flow
 * (see [CheckpointFlow]).
 */
class CaseCallbacks(
    private val cases: CaseRepository,
    private val dates: RussianDate,
    private val view: CaseView,
) {
    fun handlers(): List<CallbackHandler> = listOf(
        CallbackHandler("act:snooze") { snooze(it) },
        CallbackHandler("case:open") { open(it) },
    )

    /**
     * "act:snooze:42"   -> offer snooze lengths.
     * "act:snooze:42:7" -> reschedule action 42 by 7 days.
     */
    private suspend fun snooze(ctx: CallbackContext): OutgoingMessage {
        val actionId = ctx.params.getOrNull(0)?.toLongOrNull()?.let(::ActionId)
            ?: return OutgoingMessage("Не понял действие.")

        val days = ctx.params.getOrNull(1)?.toIntOrNull()
        if (days == null) {
            return OutgoingMessage(
                "На сколько отложить?",
                keyboard = listOf(
                    listOf(
                        Button("+3 дня", "act:snooze:${actionId.value}:3"),
                        Button("+неделя", "act:snooze:${actionId.value}:7"),
                        Button("+2 недели", "act:snooze:${actionId.value}:14"),
                    ),
                ),
            )
        }

        val action = cases.findAction(actionId) ?: return OutgoingMessage("Действие не найдено.")
        if (action.status != Action.Status.PENDING) return OutgoingMessage("Это действие уже закрыто.")

        val newAt = dates.reminderInDays(days)
        cases.rescheduleAction(actionId, newAt, timed = false) // snooze lands on a 09:00 morning -> digest
        return OutgoingMessage("Отложил: «${action.text}» → ${dates.format(newAt)}.")
    }

    private suspend fun open(ctx: CallbackContext): OutgoingMessage {
        val caseId = ctx.params.getOrNull(0)?.toLongOrNull()?.let(::CaseId)
            ?: return OutgoingMessage("Не понял кейс.")
        val card = cases.card(caseId) ?: return OutgoingMessage("Кейс не найден.")
        return view.cardMessage(card)
    }
}
