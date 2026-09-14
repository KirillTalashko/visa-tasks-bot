package com.talashko.tasks.platform.scheduler

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val log = KotlinLogging.logger {}

/**
 * Runs each job in its own coroutine: do the work, wait the interval, repeat.
 * The first run happens immediately at startup, so a reminder already overdue
 * when the bot boots goes out at once rather than one interval later.
 *
 * The runCatching around every run is the load-bearing part: without it, the
 * first exception (a network blip, a 429 from Telegram) kills the coroutine and
 * that job silently stops forever - you find out when a deadline is missed.
 *
 * [scope] must OUTLIVE main(): Bot.startPolling() returns immediately and keeps
 * the JVM alive on its own non-daemon thread, so these jobs are launched on a
 * standalone scope, not on a runBlocking scope that would be cancelled the
 * moment main() returns.
 */
class Scheduler(private val scope: CoroutineScope) {

    fun start(jobs: List<ScheduledJob>) {
        for (job in jobs) {
            log.info { "scheduling '${job.name}' every ${job.interval}" }
            scope.launch {
                while (isActive) {
                    runCatching { job.run() }
                        .onFailure { log.error(it) { "job '${job.name}' failed; will retry next tick" } }
                    delay(job.interval)
                }
            }
        }
    }
}
