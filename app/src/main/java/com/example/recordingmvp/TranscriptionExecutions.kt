package com.example.recordingmvp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job

internal class TranscriptionExecutions {
    private val active = mutableMapOf<Long, MutableSet<Job>>()

    /**
     * Register the recording before claiming its task in Room and stop if the claim fails.
     * A claim attempted after deletion finds no task, including when registration raced
     * with cancellation. Execution must cooperate with cancellation and clean up its
     * own temporary files in finally.
     */
    suspend fun <T> track(recordingId: Long, execute: suspend CoroutineScope.() -> T): T = coroutineScope {
        val execution = coroutineContext.job
        synchronized(active) {
            active.getOrPut(recordingId) { mutableSetOf() }.add(execution)
        }
        execution.invokeOnCompletion {
            synchronized(active) {
                val jobs = active[recordingId] ?: return@synchronized
                jobs.remove(execution)
                if (jobs.isEmpty()) active.remove(recordingId)
            }
        }
        execute()
    }

    /** Detaches the recording's handles and signals cancellation after deletion has committed. */
    fun cancelRecording(recordingId: Long): Int {
        val jobs = synchronized(active) { active.remove(recordingId) } ?: return 0
        // Cancel outside the lock because completion handlers may run synchronously.
        for (job in jobs) {
            try {
                job.cancel()
            } catch (_: Exception) {
                // A failing cancellation handler must not interrupt the remaining notifications.
            }
        }
        return jobs.size
    }
}
