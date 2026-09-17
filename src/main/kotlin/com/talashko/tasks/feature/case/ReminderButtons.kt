package com.talashko.tasks.feature.case

import com.talashko.tasks.feature.case.model.ActionWithClient
import com.talashko.tasks.shared.Button

/**
 * The two action buttons for a reminder row, shared by the three places that
 * render reminders (the morning digest, the timed dispatch, the /today-/week
 * lists) so they never drift apart.
 *
 * A PAYMENT reminder ("уточнить/получить оплату") offers 💰 Получил (record the
 * amount) and a reschedule, always with those fixed labels. An ordinary reminder
 * offers ✅ done / ⏰ snooze, labelled by the caller ([normalDone]/[normalSnooze] -
 * a short client name in the digest, "Готово"/"Отложить" in the timed reminder).
 */
internal fun reminderButtons(item: ActionWithClient, normalDone: String, normalSnooze: String): List<Button> {
    val id = item.action.id.value
    return if (item.action.isPayment) {
        listOf(Button("💰 Получил", "pay:got:$id"), Button("⏰ Отложить", "pay:snooze:$id"))
    } else {
        listOf(Button("✅ $normalDone", "act:done:$id"), Button("⏰ $normalSnooze", "act:snooze:$id"))
    }
}
