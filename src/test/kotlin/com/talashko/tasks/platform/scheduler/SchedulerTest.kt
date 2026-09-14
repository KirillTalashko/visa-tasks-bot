package com.talashko.tasks.platform.scheduler

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class SchedulerTest {

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Test
    fun `a job runs immediately and then repeats on its interval`() = runBlocking {
        val runs = AtomicInteger()
        val scope = scope()
        Scheduler(scope).start(listOf(ScheduledJob("tick", 25.milliseconds) { runs.incrementAndGet() }))

        delay(200)
        scope.cancel()
        // Immediate first run plus several ticks over 200ms; assert a safe lower
        // bound rather than an exact count to stay robust on a busy machine.
        assertTrue(runs.get() >= 3, "expected several runs, got ${runs.get()}")
    }

    @Test
    fun `a throwing job neither stops itself nor its neighbours`() = runBlocking {
        val good = AtomicInteger()
        val badAttempts = AtomicInteger()
        val scope = scope()
        Scheduler(scope).start(
            listOf(
                ScheduledJob("boom", 25.milliseconds) { badAttempts.incrementAndGet(); error("kaboom") },
                ScheduledJob("good", 25.milliseconds) { good.incrementAndGet() },
            ),
        )

        delay(200)
        scope.cancel()
        // The throwing job keeps being retried (runCatching swallows each throw)...
        assertTrue(badAttempts.get() >= 3, "throwing job should keep retrying, got ${badAttempts.get()}")
        // ...and the sibling is unaffected.
        assertTrue(good.get() >= 3, "sibling job should keep running, got ${good.get()}")
    }

    @Test
    fun `cancelling the scope stops the jobs`() = runBlocking {
        val runs = AtomicInteger()
        val scope = scope()
        Scheduler(scope).start(listOf(ScheduledJob("tick", 25.milliseconds) { runs.incrementAndGet() }))

        delay(100)
        scope.cancel()
        val afterCancel = runs.get()

        delay(150)
        assertEquals(afterCancel, runs.get(), "no runs must happen after the scope is cancelled")
    }
}
