package ru.neroops.feature

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Called only after the diary has committed the entry. Never offer to save that entry again. */
internal suspend fun finishSavedEntry(
    linked: Boolean,
    markRecorded: () -> Unit,
    close: () -> Unit,
    update: suspend () -> Unit,
) {
    if (linked) {
        // Checkpoint before suspension so rotation cannot restore an actionable save button.
        markRecorded()
        try {
            update()
        } catch (_: Exception) {
            // A cancelled screen must stop. A cancelled scheduler on a live screen needs a warning.
            currentCoroutineContext().ensureActive()
            return
        }
        currentCoroutineContext().ensureActive()
    }
    close()
}
