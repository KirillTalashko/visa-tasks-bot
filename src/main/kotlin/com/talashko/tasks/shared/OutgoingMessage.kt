package com.talashko.tasks.shared

/**
 * A message the bot sends: text and an optional inline keyboard.
 *
 * This is the first inhabitant of shared/ - and it earns the spot, because two
 * layers that must not depend on each other both need it: the platform router
 * builds replies with buttons, and the case feature's Notifier port sends
 * reminders with buttons. Neither may import the other, so the shared vocabulary
 * lives here. (Per architecture.md: shared/ holds only what genuinely serves two
 * or more places - this does.)
 */
data class OutgoingMessage(
    val text: String,
    /** Rows of buttons. Empty for a plain text message. */
    val keyboard: List<List<Button>> = emptyList(),
)

/**
 * One inline-keyboard button. [callbackData] is what Telegram sends back when it
 * is pressed; it is capped at 64 bytes by Telegram, so only identifiers go in
 * it, never free text.
 */
data class Button(val label: String, val callbackData: String) {
    init {
        require(label.isNotBlank()) { "button label must not be blank" }
        require(callbackData.toByteArray(Charsets.UTF_8).size in 1..64) {
            "callback_data must be 1..64 bytes, was '${callbackData}'"
        }
    }
}
