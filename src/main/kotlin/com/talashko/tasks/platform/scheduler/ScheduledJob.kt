package com.talashko.tasks.platform.scheduler

import kotlin.time.Duration

/**
 * A task a feature wants run on a fixed interval - reminder dispatch, the daily
 * digest, cleanup. Declared by a feature (or the platform) and handed to the
 * [Scheduler]; nobody has to maintain a central list of what runs when.
 */
class ScheduledJob(
    val name: String,
    val interval: Duration,
    val run: suspend () -> Unit,
)
