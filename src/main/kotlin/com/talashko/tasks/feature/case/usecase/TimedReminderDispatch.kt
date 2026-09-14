package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.feature.case.model.ActionWithClient
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.Notifier
import com.talashko.tasks.shared.Button
import com.talashko.tasks.shared.OutgoingMessage
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock

private val log = KotlinLogging.logger {}

/**
 * Delivers the reminders that carry an explicit time of day, each on its own at
 * that time. The untimed (09:00) reminders go through the morning digest
 * instead; this job and the digest split findDue's result by the `timed` flag,
 * so the two never send the same reminder.
 *
 * Same idempotency as before: send FIRST, record (markNotified) SECOND, and only
 * on a successful send - a rare duplicate beats a dropped reminder.
 */
class TimedReminderDispatch(
    private val cases: CaseRepository,
    private val notifier: Notifier,
    private val clock: Clock,
) {
    suspend operator fun invoke(): Int {
        val now = clock.now()
        val due = cases.findDue(now).filter { it.action.timed }
        var delivered = 0
        for (item in due) {
            if (notifier.notifyOwner(reminder(item))) {
                cases.markNotified(item.action.id, item.action.remindAt, now)
                delivered++
            }
        }
        if (delivered > 0) log.info { "delivered $delivered timed reminder(s)" }
        return delivered
    }

    private fun reminder(item: ActionWithClient): OutgoingMessage {
        val actionId = item.action.id.value
        val caseId = item.caseId.value
        return OutgoingMessage(
            text = "⏰ ${item.clientName} (${item.country})\n${item.action.text}",
            keyboard = listOf(
                listOf(
                    Button("✅ Готово", "act:done:$actionId"),
                    Button("⏰ Отложить", "act:snooze:$actionId"),
                    Button("📁 Кейс", "case:open:$caseId"),
                ),
            ),
        )
    }
}
