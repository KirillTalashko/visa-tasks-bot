package com.talashko.tasks.feature.case.adapter.telegram

import kotlin.time.Instant

/**
 * A conversation step can only hand one string forward through the answers map,
 * but the reminder step must carry two things: the instant AND whether a time
 * was given. These pack/unpack them as "<epochSeconds>:<timed>", e.g.
 * "1788868800:true". Used by both the intake and the checkpoint flow.
 */
internal fun encodeRemind(remindAt: Instant, timed: Boolean): String =
    "${remindAt.epochSeconds}:$timed"

internal fun decodeRemind(encoded: String): Pair<Instant, Boolean> {
    // A missing flag means a value written before the timed feature existed (a
    // dialog begun before the deploy and finished after) - treat it as untimed
    // rather than throwing on the split.
    val parts = encoded.split(":", limit = 2)
    val timed = parts.getOrNull(1)?.toBooleanStrictOrNull() ?: false
    return Instant.fromEpochSeconds(parts[0].toLong()) to timed
}
