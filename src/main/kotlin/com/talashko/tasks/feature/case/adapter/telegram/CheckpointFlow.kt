package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.ActionId
import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.model.ClientId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.ClientRepository
import com.talashko.tasks.platform.conversation.AnswerButton
import com.talashko.tasks.platform.conversation.Answers
import com.talashko.tasks.platform.conversation.BACK
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.StartResult
import com.talashko.tasks.platform.conversation.Step
import com.talashko.tasks.platform.conversation.Validation
import com.talashko.tasks.shared.OutgoingMessage
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The self-sustaining loop from feature-case.md section 1. Pressing [Готово] on
 * a reminder closes that action and immediately asks what comes next; each
 * answer creates the next action, and so the case moves itself forward. A case
 * is never planned in advance - it is grown one checkpoint at a time.
 *
 * Triggered by the callback act:done:<actionId>. The dialog is keyed by the
 * ACTION (subject "act:<id>"), not the case: an unpaid case has two pending
 * actions, and two [Готово] taps must open two independent dialogs, not clobber
 * one another.
 *
 * The [Готово]-ed action is NOT marked done until the dialog finishes. Marking
 * it in onStart would mean an abandoned checkpoint leaves an ACTIVE case with no
 * pending action at all - invisible to every reminder path. Left PENDING, an
 * abandoned checkpoint is just "reminder sent, not yet acted on", which the
 * stalled digest is built to surface.
 */
class CheckpointFlow(
    private val cases: CaseRepository,
    private val clients: ClientRepository,
    private val dates: RussianDate,
    private val clock: Clock,
) {
    fun flow(): ConversationFlow = ConversationFlow(
        id = "checkpoint",
        trigger = ConversationFlow.Trigger.ByCallback("act:done"),
        onStart = ::start,
        steps = listOf(nextActionStep(), remindStep(), outcomeStep(), closeConfirmStep()),
        onComplete = { key, answers -> OutgoingMessage(finish(key, answers)) },
    )

    private suspend fun start(param: String): StartResult {
        val actionId = param.toLongOrNull()?.let(::ActionId)
            ?: return StartResult.Abort("Не понял действие.")
        val action = cases.findAction(actionId)
            ?: return StartResult.Abort("Действие не найдено.")
        // Stale-button guard (feature-case.md section 11): a [Готово] pressed on
        // a month-old reminder must not reopen a closed checkpoint.
        if (action.status != Action.Status.PENDING) {
            return StartResult.Abort("Это действие уже закрыто.")
        }
        val case = cases.findById(action.caseId)
            ?: return StartResult.Abort("Кейс не найден.")

        // The review reminder ("отзыв / фото визы") fires on an already-CLOSED
        // case by design. Pressing [Готово] there must acknowledge it (so it
        // stops firing) but NOT reopen the loop - section 6 ends at this action.
        if (case.status != Case.Status.ACTIVE) {
            cases.completeAction(actionId, Action.Status.DONE, clock.now())
            return StartResult.Abort("Готово. Кейс уже завершён.")
        }

        // Seed the close-confirmation with the two facts it guards on, read once
        // here (the flow engine is DB-free after onStart). A closing case that is
        // unpaid or has unreceived documents gets one confirmation screen.
        val pendingDocs = cases.documentsOf(action.caseId)
            .filter { !it.received }
            .joinToString(", ") { it.name }

        return StartResult.Proceed(
            subjectId = subjectOf(actionId),
            seed = mapOf(
                "client" to "${case.clientName} (${case.country})",
                "action_id" to actionId.value.toString(),
                "case_id" to action.caseId.value.toString(),
                // Empty for a legacy client-less case: only a linked client's
                // last-contact date is refreshed on close (feature-case.md).
                "case_client_id" to (case.clientId?.value?.toString() ?: ""),
                "paid" to case.paid.toString(),
                "docs_pending" to pendingDocs,
            ),
        )
    }

    private fun nextActionStep() = Step(
        key = "next_action",
        prompt = { a -> "${a["client"]}: что дальше? Впишите следующее действие — или закройте кейс." },
        keyboard = { listOf(listOf(AnswerButton("✅ Кейс завершён", CLOSE))) },
        validate = { input ->
            val value = input.trim()
            when {
                value == CLOSE -> Validation.Accept(CLOSE)
                value.isEmpty() -> Validation.Reject("Впишите действие или нажмите «Кейс завершён».")
                // A stale button from another step (a scrolled-up "+3"/"Дали")
                // must not become a junk action.
                value in RESERVED_TOKENS -> Validation.Reject("Это кнопка другого шага. Впишите текст действия.")
                else -> Validation.Accept(value)
            }
        },
    )

    private fun remindStep() = Step(
        key = "remind_at",
        skipIf = { it["next_action"] == CLOSE },
        // Every prompt names the client: with two checkpoints open at once (the
        // digest hands out a button per reminder) a typed answer reaches the one
        // touched last, and the name is what makes that visible before it is saved.
        prompt = { a -> "${a["client"]}: когда напомнить? Кнопкой, датой («завтра», «20.09») или со временем («20.09 15:30»)." },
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

    private fun outcomeStep() = Step(
        key = "outcome",
        skipIf = { it["next_action"] != CLOSE },
        prompt = { a -> "${a["client"]}: результат по кейсу?" },
        // ↩️ Отмена rewinds to "что дальше?" - a mis-tapped "Кейс завершён" is undone
        // and the checkpoint loop continues instead of closing.
        keyboard = {
            listOf(
                listOf(
                    AnswerButton("✅ Дали", APPROVED),
                    AnswerButton("❌ Отказ", REFUSED),
                    AnswerButton("↩️ Отмена", BACK),
                ),
            )
        },
        validate = { input ->
            when (input.trim()) {
                APPROVED -> Validation.Accept(APPROVED)
                REFUSED -> Validation.Accept(REFUSED)
                else -> Validation.Reject("Нажмите «Дали» или «Отказ».")
            }
        },
    )

    /**
     * The last chance before a case is closed: shown ONLY when closing a case
     * that is still unpaid or has unreceived documents. Closing is never blocked
     * (a granted visa does not wait for your checklist) - this only surfaces what
     * is unresolved and offers to keep a payment reminder alive past close.
     */
    private fun closeConfirmStep() = Step(
        key = "close_confirm",
        skipIf = { a ->
            a["next_action"] != CLOSE || (a["paid"] == "true" && a["docs_pending"].isNullOrEmpty())
        },
        prompt = { a ->
            buildString {
                appendLine("Закрыть кейс ${a["client"]}?")
                if (a["paid"] != "true") appendLine("⚠️ Кейс не оплачен.")
                val docs = a["docs_pending"].orEmpty()
                if (docs.isNotEmpty()) appendLine("⚠️ Не отмечены документы: $docs.")
            }.trimEnd()
        },
        keyboard = { a ->
            listOf(
                buildList {
                    if (a["paid"] != "true") add(AnswerButton("💰 Оплата потом — напомню", PAY_LATER))
                    add(AnswerButton("Закрыть как есть", CLOSE_ASIS))
                    add(AnswerButton("↩️ Отмена", BACK)) // rewinds to the outcome choice
                },
            )
        },
        validate = { input ->
            when (input.trim()) {
                PAY_LATER -> Validation.Accept(PAY_LATER)
                CLOSE_ASIS -> Validation.Accept(CLOSE_ASIS)
                else -> Validation.Reject("Нажмите одну из кнопок.")
            }
        },
    )

    private suspend fun finish(key: ConversationKey, a: Answers): String {
        val actionId = a.getValue("action_id").toLong().let(::ActionId)
        val caseId = a.getValue("case_id").toLong().let(::CaseId)

        // Complete the [Готово]-ed action now, at the very end - see the class
        // note. completeAction is conditional (WHERE status='PENDING'), so this
        // is idempotent if anything retried.
        cases.completeAction(actionId, Action.Status.DONE, clock.now())

        return if (a["next_action"] == CLOSE) {
            val outcome = if (a["outcome"] == APPROVED) Case.Outcome.APPROVED else Case.Outcome.REFUSED
            // Close, retire any leftover reminders and schedule the review - atomically.
            // The Boolean says whether THIS dialog performed the close. The class
            // note allows two checkpoint dialogs open on one case; the second finds
            // it already CLOSED and gets false. EVERY side effect below must hang
            // off it, or the second dialog duplicates them.
            val closed = cases.closeWithFinalAction(caseId, outcome, ActionDraft("отзыв / фото визы", dates.reminderInDays(3)))
            if (!closed) {
                "Кейс уже был закрыт."
            } else {
                // A closed case is the client's most recent contact - stamp it so
                // the recency analytics have a date. Only this dialog's close does
                // it (hung off `closed`), and only for a client-linked case.
                a["case_client_id"].orEmpty().toLongOrNull()?.let {
                    clients.setLastContactDate(ClientId(it), dates.todayNumeric())
                }

                val verdict = if (outcome == Case.Outcome.APPROVED) "виза дали ✅" else "отказ ❌"

                // "Оплата потом": keep a payment reminder alive past close, exactly
                // like the review reminder above - and, like it, ONLY when this
                // dialog actually closed the case, so a second close adds no
                // duplicate. findDue ignores case status, so it fires from the
                // digest even though the case is closed (visa done; money owed).
                val payLater = a["close_confirm"] == PAY_LATER
                if (payLater) {
                    cases.addAction(
                        caseId,
                        ActionDraft("получить оплату", dates.reminderInDays(PAYMENT_REMIND_DAYS), isPayment = true),
                    )
                }

                buildString {
                    append("Кейс закрыт (${a["client"]}): $verdict. Напомню про отзыв/фото через 3 дня.")
                    if (payLater) append(" Про оплату — через $PAYMENT_REMIND_DAYS дн.")
                }
            }
        } else {
            val (remindAt, timed) = decodeRemind(a.getValue("remind_at"))
            val action = cases.addAction(caseId, ActionDraft(a.getValue("next_action"), remindAt, timed))
            "Готово. ${a["client"]} — дальше: «${action.text}», напомню ${dates.describe(remindAt, timed)}."
        }
    }

    private companion object {
        const val CLOSE = "__close__"
        const val APPROVED = "approved"
        const val REFUSED = "refused"
        const val PAY_LATER = "__pay_later__"
        const val CLOSE_ASIS = "__close_asis__"

        /** Default lead time for the post-close "получить оплату" reminder. */
        const val PAYMENT_REMIND_DAYS = 7

        // Sentinels from later steps that must never be accepted as a typed
        // next-action (a scrolled-up button from the outcome/close-confirm step).
        val RESERVED_TOKENS = setOf("+3", "+7", "+14", APPROVED, REFUSED, PAY_LATER, CLOSE_ASIS)

        fun subjectOf(actionId: ActionId): String = "act:${actionId.value}"
    }
}
