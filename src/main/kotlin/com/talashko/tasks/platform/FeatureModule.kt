package com.talashko.tasks.platform

import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.scheduler.ScheduledJob
import com.talashko.tasks.shared.OutgoingMessage

/**
 * How a feature tells the platform what it can do. The router and the scheduler
 * iterate over modules without knowing which features exist, so adding a feature
 * is a new module in App.kt and nothing else changes.
 *
 * Defaults are emptyList: a feature with no dialogs (or no jobs) need not
 * mention them. Button callbacks join this interface with the checkpoint loop.
 */
interface FeatureModule {
    val commands: List<Command> get() = emptyList()
    val flows: List<ConversationFlow> get() = emptyList()
    val jobs: List<ScheduledJob> get() = emptyList()
    val callbacks: List<CallbackHandler> get() = emptyList()
}

/**
 * A one-shot /command that answers with one [OutgoingMessage] - text, and
 * optionally buttons (a navigation list like /today hangs a [✅][⏰] row off
 * each reminder). Multi-step dialogs are [ConversationFlow]s instead - a Command
 * neither holds state nor waits.
 */
class Command(
    /** Without the leading slash: "today", not "/today". */
    val name: String,
    /** One line for the generated /help. */
    val help: String,
    val handler: suspend (CommandContext) -> OutgoingMessage,
)

data class CommandContext(
    val chatId: Long,
    /** Whitespace-separated words after the command, e.g. /case Иванов -> ["Иванов"]. */
    val args: List<String>,
)
