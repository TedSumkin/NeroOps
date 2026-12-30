package ru.neroops

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.reminders.dispatchReminder

@OptIn(ExperimentalCoroutinesApi::class)
class ReminderDispatchTest {
    @Test
    fun slowMigrationReleasesBroadcastAndRecalculatesOnlyAfterUnlock() = runTest {
        val ready = CompletableDeferred<Boolean>()
        var refreshes = 0
        var scheduled = 0
        var finished = 0
        val refresh: suspend () -> Unit = { if (ready.await()) refreshes++ }
        val receiver = launch {
            dispatchReminder(
                refresh = refresh,
                enqueue = {
                    scheduled++
                    backgroundScope.launch { refresh() }
                },
                finish = { finished++ },
            )
        }

        advanceTimeBy(5_000)
        assertEquals(1, finished)
        assertEquals(1, scheduled)
        assertTrue(receiver.isCompleted)
        assertTrue(ready.isActive)
        assertEquals(0, refreshes)

        ready.complete(true)
        runCurrent()
        assertEquals(1, refreshes)
        assertEquals(1, finished)
    }

    @Test
    fun unlockedDiaryRecalculatesImmediatelyWithoutSchedulingASecondPass() = runTest {
        val events = mutableListOf<String>()
        dispatchReminder(
            refresh = { events += "now" },
            enqueue = { events += "later" },
            finish = { events += "finish" },
        )
        assertEquals(listOf("now", "finish"), events)
    }

    @Test
    fun slowSchedulerAcknowledgementCannotHoldTheBroadcastOpen() = runTest {
        val ready = CompletableDeferred<Boolean>()
        val persisted = CompletableDeferred<Unit>()
        var scheduled = false
        var finished = 0
        launch {
            dispatchReminder(
                refresh = { ready.await() },
                enqueue = {
                    scheduled = true
                    persisted.await()
                },
                finish = { finished++ },
            )
        }

        advanceTimeBy(5_000)
        assertEquals(1, finished)
        assertTrue(scheduled)
        assertTrue(ready.isActive)
        persisted.complete(Unit)
        ready.complete(true)
        runCurrent()
        assertEquals(1, finished)
    }
}
