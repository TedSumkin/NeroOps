package ru.neroops.reminders

internal suspend fun dispatchReminder(
    refresh: suspend () -> Unit,
    enqueue: suspend () -> Unit,
    finish: () -> Unit,
) {
    try {
        refresh()
    } finally {
        finish()
    }
}
