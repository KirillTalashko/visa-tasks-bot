package com.talashko.tasks.platform

import com.talashko.tasks.shared.OutgoingMessage

/**
 * A one-shot response to a button press - snooze a reminder, open a case card.
 * Multi-step reactions (the checkpoint) are ConversationFlows triggered
 * ByCallback instead; a CallbackHandler neither holds state nor waits.
 *
 * Matched by [prefix] against the callback_data: "act:snooze" matches
 * "act:snooze:42" and "act:snooze:42:7". The segments after the prefix arrive
 * as [CallbackContext.params].
 */
class CallbackHandler(
    val prefix: String,
    val handle: suspend (CallbackContext) -> OutgoingMessage,
)

data class CallbackContext(
    val chatId: Long,
    /** Segments after the matched prefix: "act:snooze:42:7" -> ["42", "7"]. */
    val params: List<String>,
)
