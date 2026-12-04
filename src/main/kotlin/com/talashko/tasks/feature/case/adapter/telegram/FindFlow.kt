package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.StartResult
import com.talashko.tasks.platform.conversation.Step
import com.talashko.tasks.platform.conversation.Validation
import com.talashko.tasks.shared.OutgoingMessage

/**
 * A `/command <query>` that finds something and shows it. Given the query inline
 * (`/case Иванов`) it resolves at once; bare (`/case`) it asks and captures the
 * next message as the query - which is the whole point, because a command that
 * only prints a hint lets the typed surname leak into whatever dialog was last
 * open (the trap the old /new left behind).
 *
 * [resolve] does the search and renders the result - a card, a menu, or a
 * pick-list with buttons - so this stays generic across /case, /edit and /docs.
 */
class FindFlow(
    private val command: String,
    private val help: String,
    private val prompt: String,
    private val resolve: suspend (query: String) -> OutgoingMessage,
) {
    fun flow(): ConversationFlow = ConversationFlow(
        id = "find-$command",
        trigger = ConversationFlow.Trigger.ByCommand(command),
        help = help,
        // An inline argument resolves straight to the result and never opens a
        // dialog; a bare command opens a one-step dialog under its own subject, so
        // the reply routes here rather than to another open questionnaire.
        onStart = { param ->
            if (param.isBlank()) StartResult.Proceed(subjectId = "find:$command")
            else StartResult.Abort(resolve(param))
        },
        steps = listOf(
            Step(
                key = "query",
                prompt = { prompt },
                validate = { input ->
                    val q = input.trim()
                    if (q.isEmpty()) Validation.Reject(prompt) else Validation.Accept(q)
                },
            ),
        ),
        onComplete = { _, answers -> resolve(answers.getValue("query")) },
    )
}
