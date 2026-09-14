package com.talashko.tasks.feature.case.port

import com.talashko.tasks.shared.OutgoingMessage

/**
 * Sends a message to the bot's owner. Declared here, in the domain, because the
 * dispatch use case is the one that needs it - the interface belongs to the
 * user, not to the Telegram implementation that lives out in the adapter.
 *
 * Takes an [OutgoingMessage] (from shared/), so a reminder can carry its
 * [Готово]/[Отложить]/[Кейс] buttons.
 *
 * Returns whether the message was actually delivered. That Boolean is not
 * cosmetic: the dispatcher records a reminder as sent ONLY when it comes back
 * true, so a failed send (network down, owner not yet configured) leaves the
 * reminder unmarked and it is retried on the next tick instead of being lost.
 */
interface Notifier {
    suspend fun notifyOwner(message: OutgoingMessage): Boolean
}
