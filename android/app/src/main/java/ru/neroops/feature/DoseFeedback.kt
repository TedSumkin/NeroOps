package ru.neroops.feature

internal suspend fun finishSavedEntry(
    linked: Boolean,
    markRecorded: () -> Unit,
    close: () -> Unit,
    update: suspend () -> Unit,
) {
    if (linked) {
        markRecorded()
        runCatching { update() }
    }
    close()
}
