package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionId
import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.platform.conversation.AnswerButton
import com.talashko.tasks.platform.conversation.Answers
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.StartResult
import com.talashko.tasks.platform.conversation.Step
import com.talashko.tasks.platform.conversation.Validation
import com.talashko.tasks.shared.OutgoingMessage
import kotlin.time.Instant

/**
 * The two reactions to a PAYMENT reminder ("уточнить/получить оплату"): 💰 Получил
 * records how much came in, and ⏰ Отложить reschedules it to a date you type. Both
 * are ByCallback flows (like the checkpoint) so the reply routes to its own dialog.
 *
 * 💰 Получил adds the entered amount to the case (partial payments accumulate) and
 * closes the reminder; once the cost is covered the case reads "оплачено", which is
 * what lifts "Оплачено" on the dashboard.
 */
class PaymentActions(
    private val cases: CaseRepository,
    private val dates: RussianDate,
) {
    fun gotFlow(): ConversationFlow = ConversationFlow(
        id = "pay-got",
        trigger = ConversationFlow.Trigger.ByCallback("pay:got"),
        onStart = ::startGot,
        steps = listOf(amountStep()),
        onComplete = { key, answers -> OutgoingMessage(finishGot(key, answers)) },
    )

    fun snoozeFlow(): ConversationFlow = ConversationFlow(
        id = "pay-snooze",
        trigger = ConversationFlow.Trigger.ByCallback("pay:snooze"),
        onStart = ::startSnooze,
        steps = listOf(dateStep()),
        onComplete = { key, answers -> OutgoingMessage(finishSnooze(key, answers)) },
    )

    // --- 💰 Получил -------------------------------------------------------

    private suspend fun startGot(param: String): StartResult {
        val action = resolvePayment(param) ?: return StartResult.Abort("Это напоминание уже закрыто.")
        val case = cases.findById(action.caseId) ?: return StartResult.Abort("Кейс не найден.")
        return StartResult.Proceed(
            subjectId = "pay:got:${action.id.value}",
            seed = mapOf(
                "action_id" to action.id.value.toString(),
                "case_id" to action.caseId.value.toString(),
                "cost" to case.cost.toString(),
                "paid" to case.paidAmount.toString(),
            ),
        )
    }

    private fun amountStep() = Step(
        key = "amount",
        prompt = { a ->
            val cost = a["cost"]?.toIntOrNull() ?: 0
            val paid = a["paid"]?.toIntOrNull() ?: 0
            val tail = if (cost > 0) " (стоимость ${money(cost)}, уже оплачено ${money(paid)})" else ""
            "Сколько получено, ₽?$tail"
        },
        validate = { input ->
            when (val amount = parseMoney(input)) {
                null -> Validation.Reject("Нужна сумма числом, например 15000.")
                else -> Validation.Accept(amount.toString())
            }
        },
    )

    private suspend fun finishGot(key: ConversationKey, a: Answers): String {
        val actionId = ActionId(a.getValue("action_id").toLong())
        val caseId = CaseId(a.getValue("case_id").toLong())
        val amount = a.getValue("amount").toInt()

        if (!cases.receivePayment(actionId, amount)) return "Это напоминание уже закрыто."

        val case = cases.findById(caseId) ?: return "Оплата записана."
        val tail = when {
            case.cost <= 0 -> ""
            case.paidAmount >= case.cost -> ", оплачено полностью"
            else -> ", остаток ${money(case.cost - case.paidAmount)}"
        }
        val note = if (case.cost > 0) "оплачено ${money(case.paidAmount)} из ${money(case.cost)}"
        else "оплачено ${money(case.paidAmount)}"
        return "💰 Записал оплату +${money(amount)}. По кейсу $note$tail."
    }

    // --- ⏰ Отложить ------------------------------------------------------

    private suspend fun startSnooze(param: String): StartResult {
        val action = resolvePayment(param) ?: return StartResult.Abort("Это напоминание уже закрыто.")
        return StartResult.Proceed(
            subjectId = "pay:snooze:${action.id.value}",
            seed = mapOf("action_id" to action.id.value.toString()),
        )
    }

    private fun dateStep() = Step(
        key = "remind_at",
        prompt = { "Когда напомнить об оплате? Кнопкой или датой («20.09», «+7»)." },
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
                // Payment reminders ride the 09:00 digest (untimed) - rescheduleAction
                // forces timed=0 - so a time of day would be stored yet never honored.
                // Ask for a date only rather than confirm a time that won't happen.
                is RussianDate.Parsed.Ok ->
                    if (parsed.timed) Validation.Reject("Для оплаты укажи только дату, без времени: «20.09», «+7».")
                    else Validation.Accept(parsed.remindAt.epochSeconds.toString())
                is RussianDate.Parsed.Error -> Validation.Reject(parsed.message)
            }
        },
    )

    private suspend fun finishSnooze(key: ConversationKey, a: Answers): String {
        val actionId = ActionId(a.getValue("action_id").toLong())
        val remindAt = Instant.fromEpochSeconds(a.getValue("remind_at").toLong())
        return if (cases.rescheduleAction(actionId, remindAt)) {
            "Отложил оплату → ${dates.describe(remindAt, timed = false)}."
        } else {
            "Это напоминание уже закрыто."
        }
    }

    // --- shared -----------------------------------------------------------

    /** The action if it is a still-open payment reminder; null otherwise (stale button). */
    private suspend fun resolvePayment(param: String): Action? {
        val action = param.toLongOrNull()?.let(::ActionId)?.let { cases.findAction(it) } ?: return null
        return action.takeIf { it.status == Action.Status.PENDING && it.isPayment }
    }

    private companion object {
        /** null = reject; a non-negative number = accept. Spaces in "15 000" are dropped. */
        fun parseMoney(raw: String): Int? {
            val digits = raw.trim().replace(" ", "")
            if (digits.isEmpty()) return null
            return if (digits.all { it.isDigit() }) digits.toIntOrNull() else null
        }

        /** "40000" -> "40 000 ₽": non-negative amounts only, so no sign handling. */
        fun money(n: Int): String = "${n.toString().reversed().chunked(3).joinToString(" ").reversed()} ₽"
    }
}
