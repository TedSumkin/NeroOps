package ru.neroops.reminders

import kotlinx.coroutines.*

private const val MAX_REFRESH_MS = 2_000L
private const val MAX_ENQUEUE_MS = 2_000L

internal suspend fun dispatchReminder(
    refresh: suspend () -> Unit,
    enqueue: suspend () -> Unit,
    finish: () -> Unit,
) = supervisorScope {
    try {
        // Bound the wait, even if a file read or WorkManager initialization blocks an IO thread.
        val immediate = async { refresh() }
        val completed = withTimeoutOrNull(MAX_REFRESH_MS) { immediate.await() }
        if (completed == null) {
            // Only cancel this receiver's attempt. Application startup owns the shared Deferred.
            immediate.cancel()
            val accepted = async { enqueue() }
            withTimeoutOrNull(MAX_ENQUEUE_MS) { accepted.await() }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // The app's profile monitor also recalculates on open. Never log private diary details.
    } finally {
        // Release the broadcast before supervisorScope waits for any remaining child.
        finish()
    }
}
