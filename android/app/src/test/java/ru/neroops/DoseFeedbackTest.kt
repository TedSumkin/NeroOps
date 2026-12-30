package ru.neroops

import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.feature.finishSavedEntry

class DoseFeedbackTest {
    private val events = mutableListOf<String>()

    private suspend fun finish(linked: Boolean = true, update: suspend () -> Unit = {}) =
        finishSavedEntry(
            linked,
            markRecorded = { events.add("recorded") },
            close = { events.add("closed") },
        ) {
            events.add("update")
            update()
        }

    @Test
    fun unrelatedEntryClosesWithoutTouchingReminders() = runBlocking {
        finish(linked = false)
        assertEquals(listOf("closed"), events)
    }

    @Test
    fun successfulUpdateClosesTheSavedForm() = runBlocking {
        finish()
        assertEquals(listOf("recorded", "update", "closed"), events)
    }

    @Test
    fun storageFailureKeepsTheRecordedStateUntilAcknowledged() = runBlocking {
        finish { throw IOException("sensitive details") }
        assertEquals(listOf("recorded", "update"), events)
    }

    @Test
    fun cancelledSchedulerWithActiveScreenAlsoLeavesTheWarning() = runBlocking {
        finish { throw CancellationException("scheduler stopped") }
        assertTrue(isActive)
        assertEquals(listOf("recorded", "update"), events)
    }

    @Test
    fun cancelledScreenDoesNotSwallowCancellationOrCloseTheForm() = runBlocking {
        val job = launch {
            finish {
                currentCoroutineContext().cancel()
                throw CancellationException("screen gone")
            }
            events.add("continued")
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("recorded", "update"), events)
    }
}
