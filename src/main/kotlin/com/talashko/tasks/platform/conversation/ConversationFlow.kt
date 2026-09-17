package com.talashko.tasks.platform.conversation

import com.talashko.tasks.shared.OutgoingMessage
import kotlin.time.Instant

/** Everything a flow has collected so far: step key -> answer. */
typealias Answers = Map<String, String>

/**
 * The reserved answer value of a "go back one step" button. A step offers it as an
 * [AnswerButton]'s value; the router intercepts it before validation and re-renders
 * the previous runnable step, so an outcome/close choice can be taken back and the
 * checkpoint loop continued. Chosen to match the other `__x__` sentinels.
 */
const val BACK = "__back__"

/**
 * Identifies one dialog. The subject is what the dialog is about ("case:42") so
 * that several dialogs can be open in one chat at once; the intake questionnaire
 * has no subject yet and uses the empty string.
 */
data class ConversationKey(val chatId: Long, val subjectId: String = "")

/** A dialog in progress, persisted so it survives a restart mid-questionnaire. */
data class ConversationState(
    val key: ConversationKey,
    val flowId: String,
    val stepIndex: Int,
    val answers: Answers,
    val startedAt: Instant,
    val updatedAt: Instant,
)

/**
 * The outcome of validating one answer.
 *
 * Three cases, not two: a confirmation step needs to be able to ABORT the whole
 * flow ("нет" to "сохранить?"), which is neither accepting an answer nor asking
 * again.
 */
sealed interface Validation {
    data class Accept(val value: String) : Validation
    data class Reject(val message: String) : Validation
    data class Cancel(val message: String) : Validation
}

/**
 * A button offered as an answer to a step. [value] is what reaches the step's
 * validate when pressed - the router wraps it into the actual callback_data, so
 * a step never has to think about the wire format.
 */
data class AnswerButton(val label: String, val value: String)

/**
 * One question in a flow.
 *
 * [prompt] is a function of the answers so far, not a constant, because a
 * summary/confirmation step must render what has been collected. [keyboard]
 * offers buttons; an answer may still be typed instead, so validate sees either
 * the pressed button's value or the typed text.
 */
class Step(
    val key: String,
    /**
     * The question. `suspend` because a few steps look something up to phrase it -
     * the /client intake's "Семья?" searches namesakes to suggest a family code.
     * A plain (non-DB) prompt is just a lambda that never suspends.
     */
    val prompt: suspend (Answers) -> String,
    val validate: (String) -> Validation = { Validation.Accept(it.trim()) },
    /** Button ROWS offered as answers (empty = none). Rows let a long list - the
     * intake's country picker - wrap instead of crowding one line. */
    val keyboard: (Answers) -> List<List<AnswerButton>> = { emptyList() },
    /** Skip this step when the answers so far make it pointless. */
    val skipIf: (Answers) -> Boolean = { false },
)

/**
 * What [ConversationFlow.onStart] decides when a flow is triggered: go ahead
 * (under a subject, optionally seeding some answers), or abort with a message.
 * The checkpoint flow uses it to mark the action done and refuse a stale button.
 */
sealed interface StartResult {
    data class Proceed(val subjectId: String, val seed: Answers = emptyMap()) : StartResult

    /**
     * Do not start the dialog; show [reply] instead. Usually a short refusal, but
     * a command-triggered flow given an inline argument (`/case Иванов`) resolves
     * it here and aborts with the finished card - so [reply] carries a full
     * message, buttons and all. The String overload keeps the common "just text"
     * refusal terse.
     */
    data class Abort(val reply: OutgoingMessage) : StartResult {
        constructor(text: String) : this(OutgoingMessage(text))
    }
}

/**
 * A scripted multi-step dialog. The feature declares it; the platform runs it.
 *
 * [onStart] runs the moment the flow is triggered, before the first question -
 * it chooses the subject and can do the entering side effect (mark an action
 * done) or refuse. [onComplete] runs after the last step and does the closing
 * work (create the next action, close the case), returning the message to show.
 */
class ConversationFlow(
    val id: String,
    val trigger: Trigger,
    val steps: List<Step>,
    val onComplete: suspend (ConversationKey, Answers) -> OutgoingMessage,
    val onStart: suspend (param: String) -> StartResult = { StartResult.Proceed(subjectId = "") },
    /** One line for the generated /help, for command-triggered flows. */
    val help: String = "",
) {
    init {
        require(steps.isNotEmpty()) { "flow '$id' has no steps" }
        require(steps.map { it.key }.toSet().size == steps.size) { "flow '$id' has duplicate step keys" }
    }

    sealed interface Trigger {
        /** Started by the owner typing /command. The intake questionnaire. */
        data class ByCommand(val command: String) : Trigger

        /** Started by pressing a button whose callback_data begins with [prefix], e.g. "act:done". */
        data class ByCallback(val prefix: String) : Trigger
    }
}
