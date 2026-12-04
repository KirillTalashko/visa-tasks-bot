package com.talashko.tasks.platform.conversation

import com.talashko.tasks.platform.Command
import com.talashko.tasks.platform.CommandContext
import com.talashko.tasks.platform.CallbackContext
import com.talashko.tasks.platform.CallbackHandler
import com.talashko.tasks.platform.FeatureModule
import com.talashko.tasks.shared.Button
import com.talashko.tasks.shared.OutgoingMessage
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock

private val log = KotlinLogging.logger {}

/**
 * Turns an incoming message or button press into a reply. This is the whole
 * conversation engine, and it is Telegram-free: it speaks in chat ids, strings
 * and [OutgoingMessage]s, so it can be driven from a test without a bot. The
 * Telegram adapter does nothing but hand input in and send the reply back.
 *
 * Routing of button presses:
 *   - "flow:<subject>=<value>"  -> an answer to the dialog on <subject>. The
 *     subject travels in the button, so a press always reaches its own dialog
 *     even when several are open - no reliance on which one is "active".
 *   - "act:done:42" etc.        -> starts a ByCallback flow, or runs a one-shot
 *     CallbackHandler, matched by prefix.
 */
class ConversationRouter(
    modules: List<FeatureModule>,
    private val store: ConversationStore,
    private val clock: Clock,
    /**
     * Whether OWNER_CHAT_ID is configured. When it is not, the bot answers
     * everyone (so you can discover your chat id via /start) but delivers no
     * reminders - so /start says so loudly instead of pretending all is well.
     */
    private val ownerConfigured: Boolean = true,
) {
    private val simpleCommands: Map<String, Command> =
        modules.flatMap { it.commands }.associateBy { it.name }

    private val flows: List<ConversationFlow> = modules.flatMap { it.flows }
    private val flowById: Map<String, ConversationFlow> = flows.associateBy { it.id }

    private val flowByCommand: Map<String, ConversationFlow> =
        flows.mapNotNull { f -> (f.trigger as? ConversationFlow.Trigger.ByCommand)?.let { it.command to f } }.toMap()

    private val flowsByCallback: List<Pair<String, ConversationFlow>> =
        flows.mapNotNull { f -> (f.trigger as? ConversationFlow.Trigger.ByCallback)?.let { it.prefix to f } }

    private val callbackHandlers: List<CallbackHandler> = modules.flatMap { it.callbacks }

    init {
        for (reserved in RESERVED) {
            require(reserved !in flowByCommand && reserved !in simpleCommands) { "'$reserved' is reserved" }
        }
        val clash = flowByCommand.keys intersect simpleCommands.keys
        require(clash.isEmpty()) { "commands declared as both a flow and a plain command: $clash" }
    }

    // --- commands ---------------------------------------------------------

    suspend fun onCommand(chatId: Long, name: String, args: List<String>): OutgoingMessage {
        when (name) {
            "start" -> return text(greeting(chatId))
            "cancel" -> return text(cancel(chatId))
            "help" -> return text(helpText())
        }
        // A command-triggered flow receives its inline argument as the param, so
        // `/case Иванов` resolves at once while a bare `/case` opens the dialog.
        flowByCommand[name]?.let { return startFlow(chatId, it, param = args.joinToString(" ").trim()) }
        simpleCommands[name]?.let { command ->
            return runCatching { command.handler(CommandContext(chatId, args)) }
                .getOrElse {
                    log.error(it) { "command /$name failed" }
                    text("Что-то пошло не так. Записал ошибку в лог.")
                }
        }
        return text("Не знаю такой команды. /help — список.")
    }

    // --- plain text -------------------------------------------------------

    suspend fun onText(chatId: Long, message: String): OutgoingMessage {
        // A typed answer carries no subject, so it goes to whichever dialog is
        // active (the last one a button opened), or the subject-less intake.
        val subject = store.activeSubject(chatId) ?: ""
        return when (val load = load(chatId, subject)) {
            is Load.Ready -> advance(load.flow, load.state, message)
            Load.Stale -> text("Диалог устарел и был отменён. /help — что я умею.")
            Load.None -> text("Не понимаю. /help — что я умею, /client — клиент и кейс.")
        }
    }

    // --- button presses ---------------------------------------------------

    suspend fun onCallback(chatId: Long, data: String): OutgoingMessage {
        if (data.startsWith(FLOW_PREFIX)) return onFlowAnswer(chatId, data.removePrefix(FLOW_PREFIX))

        flowsByCallback.firstOrNull { matches(it.first, data) }?.let { (prefix, flow) ->
            return startFlow(chatId, flow, param = paramAfter(prefix, data))
        }
        callbackHandlers.firstOrNull { matches(it.prefix, data) }?.let { handler ->
            val params = paramAfter(handler.prefix, data).split(":").filter { it.isNotEmpty() }
            return runCatching { handler.handle(CallbackContext(chatId, params)) }
                .getOrElse {
                    log.error(it) { "callback '${handler.prefix}' failed" }
                    text("Что-то пошло не так. Записал ошибку в лог.")
                }
        }
        return text("Неизвестная кнопка.")
    }

    private suspend fun onFlowAnswer(chatId: Long, body: String): OutgoingMessage {
        val eq = body.indexOf('=')
        if (eq < 0) return text("Кнопка устарела.")
        val subject = body.substring(0, eq)
        val value = body.substring(eq + 1)
        return when (val load = load(chatId, subject)) {
            is Load.Ready -> advance(load.flow, load.state, value)
            Load.Stale -> text("Диалог устарел и был отменён. /help — что я умею.")
            Load.None -> text("Этот диалог уже завершён.")
        }
    }

    // --- flow machinery ---------------------------------------------------

    private suspend fun startFlow(chatId: Long, flow: ConversationFlow, param: String): OutgoingMessage {
        val start = runCatching { flow.onStart(param) }.getOrElse {
            log.error(it) { "onStart of flow '${flow.id}' failed" }
            return text("Что-то пошло не так. Записал ошибку в лог.")
        }
        when (start) {
            is StartResult.Abort -> return start.reply
            is StartResult.Proceed -> {
                val key = ConversationKey(chatId, start.subjectId)
                val now = clock.now()
                // Route later typed answers to this dialog: intake (empty subject)
                // clears any pointer, a subjectful flow points at itself.
                if (start.subjectId.isEmpty()) store.clearActiveSubject(chatId)
                else store.setActiveSubject(chatId, start.subjectId, now)

                val firstIndex = nextRunnableStep(flow, from = 0, answers = start.seed)
                if (firstIndex == null) {
                    deleteDialog(chatId, key)
                    return complete(flow, key, start.seed)
                }
                store.save(ConversationState(key, flow.id, firstIndex, start.seed, now, now))
                return render(flow.steps[firstIndex], start.seed, start.subjectId)
            }
        }
    }

    private suspend fun advance(flow: ConversationFlow, state: ConversationState, input: String): OutgoingMessage {
        // A "back" button is not an answer: rewind to the previous runnable step and
        // re-render it, so the operator can take back an outcome/close choice. The
        // kept answers are harmless - the step they return to overwrites its own.
        if (input == BACK) {
            val prev = previousRunnableStep(flow, before = state.stepIndex, answers = state.answers)
                ?: return render(flow.steps[state.stepIndex], state.answers, state.key.subjectId)
            store.save(state.copy(stepIndex = prev, updatedAt = clock.now()))
            pointAt(state.key)
            return render(flow.steps[prev], state.answers, state.key.subjectId)
        }

        val step = flow.steps[state.stepIndex]
        return when (val result = step.validate(input)) {
            is Validation.Reject -> text(result.message) // stay on the step; nothing saved
            is Validation.Cancel -> {
                deleteDialog(state.key.chatId, state.key)
                text(result.message)
            }
            is Validation.Accept -> {
                val answers = state.answers + (step.key to result.value)
                val nextIndex = nextRunnableStep(flow, from = state.stepIndex + 1, answers = answers)
                if (nextIndex == null) {
                    deleteDialog(state.key.chatId, state.key)
                    return complete(flow, state.key, answers)
                }
                store.save(state.copy(stepIndex = nextIndex, answers = answers, updatedAt = clock.now()))
                pointAt(state.key)
                render(flow.steps[nextIndex], answers, state.key.subjectId)
            }
        }
    }

    /** Deletes state before onComplete, so a throw there does not leave the dialog stuck open. */
    private suspend fun complete(flow: ConversationFlow, key: ConversationKey, answers: Answers): OutgoingMessage =
        runCatching { flow.onComplete(key, answers) }.getOrElse {
            log.error(it) { "onComplete of flow '${flow.id}' failed" }
            text("Не удалось сохранить. Ничего не создано, записал ошибку в лог.")
        }

    private sealed interface Load {
        data class Ready(val flow: ConversationFlow, val state: ConversationState) : Load
        /** There is no dialog here at all. */
        object None : Load
        /** There was one, but the running build no longer fits it; it was dropped. */
        object Stale : Load
    }

    /**
     * Loads the dialog at (chatId, subject), dropping it if the running build no
     * longer has its flow or has reshaped it to fewer steps - either would throw
     * on the next indexing and wedge the chat until /cancel.
     */
    private suspend fun load(chatId: Long, subject: String): Load {
        val state = store.find(ConversationKey(chatId, subject)) ?: return Load.None
        val flow = flowById[state.flowId]
        if (flow == null || state.stepIndex !in flow.steps.indices) {
            log.warn { "dropping stale state for flow '${state.flowId}' step ${state.stepIndex}" }
            deleteDialog(chatId, state.key)
            return Load.Stale
        }
        return Load.Ready(flow, state)
    }

    /**
     * Typing follows the dialog the operator last touched: answering one by button
     * re-points text at it, so the newest prompt on screen is always the one a typed
     * answer reaches. Two open dialogs (the digest hands out eight buttons at once)
     * otherwise leave a live prompt that only its own buttons can answer.
     *
     * Called wherever the state is saved, which also pins the pointer's lifetime to
     * the dialog's: the cleanup expires `conversation_state` by its last step and
     * `active_subject` by this timestamp, so a long-running dialog can no longer
     * outlive its own routing and start answering "Не понимаю" to typed input.
     */
    private suspend fun pointAt(key: ConversationKey) {
        if (key.subjectId.isEmpty()) store.clearActiveSubject(key.chatId)
        else store.setActiveSubject(key.chatId, key.subjectId, clock.now())
    }

    private suspend fun deleteDialog(chatId: Long, key: ConversationKey) {
        store.delete(key)
        // Clear the active pointer only if it named this dialog, so ending one
        // dialog does not silently detach another that is still open.
        if (key.subjectId.isNotEmpty() && store.activeSubject(chatId) == key.subjectId) {
            store.clearActiveSubject(chatId)
        }
    }

    // --- rendering & helpers ----------------------------------------------

    private suspend fun render(step: Step, answers: Answers, subject: String): OutgoingMessage {
        val keyboard = step.keyboard(answers).map { row ->
            row.map { Button(it.label, "$FLOW_PREFIX$subject=${it.value}") }
        }
        return OutgoingMessage(step.prompt(answers), keyboard)
    }

    private suspend fun cancel(chatId: Long): String {
        val subject = store.activeSubject(chatId) ?: ""
        val key = ConversationKey(chatId, subject)
        return if (store.find(key) != null) {
            deleteDialog(chatId, key)
            "Отменено."
        } else {
            "Нечего отменять."
        }
    }

    private fun greeting(chatId: Long): String =
        if (ownerConfigured) {
            "Привет! Я на месте. Твой chat id: $chatId\n/help — что я умею."
        } else {
            "Привет! Твой chat id: $chatId\n\n" +
                "⚠️ OWNER_CHAT_ID не задан — напоминания приходить НЕ будут.\n" +
                "Впиши OWNER_CHAT_ID=$chatId в окружение и перезапусти бота."
        }

    private fun helpText(): String = buildList {
        flowByCommand.entries.sortedBy { it.key }.forEach { (name, flow) ->
            add(if (flow.help.isBlank()) "/$name" else "/$name — ${flow.help}")
        }
        simpleCommands.values.sortedBy { it.name }.forEach { add("/${it.name} — ${it.help}") }
        add("/cancel — прервать текущий диалог")
    }.joinToString("\n")

    private fun nextRunnableStep(flow: ConversationFlow, from: Int, answers: Answers): Int? {
        var i = from
        while (i < flow.steps.size) {
            if (!flow.steps[i].skipIf(answers)) return i
            i++
        }
        return null
    }

    /** The nearest runnable step before [before], or null if there is none (at the start). */
    private fun previousRunnableStep(flow: ConversationFlow, before: Int, answers: Answers): Int? {
        var i = before - 1
        while (i >= 0) {
            if (!flow.steps[i].skipIf(answers)) return i
            i--
        }
        return null
    }

    private companion object {
        const val FLOW_PREFIX = "flow:"
        val RESERVED = setOf("start", "help", "cancel")

        fun text(message: String) = OutgoingMessage(message)

        /** A prefix matches "act:done:42" when the data is the prefix or starts with prefix + ":". */
        fun matches(prefix: String, data: String): Boolean = data == prefix || data.startsWith("$prefix:")

        fun paramAfter(prefix: String, data: String): String = if (data == prefix) "" else data.removePrefix("$prefix:")
    }
}
