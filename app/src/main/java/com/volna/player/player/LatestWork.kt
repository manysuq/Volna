package com.volna.player.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Main-thread owner for async UI intent: a newer intent cancels and supersedes the older one. */
internal class LatestWork {
    private var generation = 0L
    private var job: Job? = null

    fun token(): Long = generation
    fun owns(token: Long): Boolean = token == generation

    fun cancel() {
        generation++
        job?.cancel()
        job = null
    }

    fun launch(scope: CoroutineScope, work: suspend (Long) -> Unit) {
        cancel()
        val token = generation
        // Assign before running: on Main.immediate work may hand off to a
        // newer request before the first suspension.
        val next = scope.launch(start = CoroutineStart.LAZY) { work(token) }
        job = next
        next.start()
    }
}
