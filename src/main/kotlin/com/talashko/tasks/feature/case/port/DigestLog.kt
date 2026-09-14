package com.talashko.tasks.feature.case.port

import kotlinx.datetime.LocalDate
import kotlin.time.Instant

/**
 * Remembers which days the morning digest already went out.
 *
 * Exists because "did I send today's digest?" must survive a restart. Keeping
 * that flag in memory means a restart at 09:05 sends the digest a second time -
 * the same class of bug as re-sending every reminder, just less obvious.
 *
 * The day is a LOCAL date (TZ_DISPLAY), not an instant: the question is about
 * the operator's calendar day, and near midnight UTC that is a different date.
 */
interface DigestLog {

    /** True if a digest is already recorded for [date]. */
    suspend fun wasSentOn(date: LocalDate): Boolean

    /**
     * Records the digest for [date].
     *
     * Returns false if a row for that date already existed, without touching
     * it. That makes the check-and-record pair atomic: two dispatch passes
     * racing at 09:00 cannot both decide they are the first.
     */
    suspend fun recordSent(date: LocalDate, at: Instant, actionCount: Int): Boolean
}
