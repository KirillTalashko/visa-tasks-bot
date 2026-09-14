package com.talashko.tasks.platform.conversation

import com.talashko.tasks.platform.scheduler.ScheduledJob
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

private val log = KotlinLogging.logger {}

/**
 * Deletes dialogs the owner started and abandoned (feature-case.md section 4:
 * "брошенный диалог протухает через 24 часа"). Without it a half-finished
 * questionnaire would sit forever and, once the checkpoint loop keys dialogs by
 * subject, could block a fresh one on the same subject.
 *
 * Platform-level, so it lives here rather than inside a feature; the composition
 * root schedules its [job] alongside the feature jobs.
 */
class ConversationCleanup(
    private val store: ConversationStore,
    private val clock: Clock,
    private val ttl: Duration = 24.hours,
) {
    fun job(): ScheduledJob = ScheduledJob("conversation-cleanup", interval = 1.hours) { sweep() }

    suspend fun sweep() {
        val cutoff = clock.now() - ttl
        val removed = store.deleteStale(stateOlderThan = cutoff, subjectOlderThan = cutoff)
        if (removed > 0) log.info { "cleaned up $removed abandoned dialog(s)" }
    }
}
