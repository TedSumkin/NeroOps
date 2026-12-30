package ru.neroops

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.neroops.data.local.*

@RunWith(AndroidJUnit4::class)
class EncryptedStorageTest {
    private inline fun DiaryDb.whileOpen(block: (DiaryDb) -> Unit) {
        try {
            block(this)
        } finally {
            close()
        }
    }

    @Test
    fun refusesUnsafeDestinationAndEmptyKeyWithoutReplacingTheSource() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "test-${freshId()}.db"
        val file = context.getDatabasePath(name)
        val staging = File(file.path + ".encrypted")
        val op = Operation(freshId(), freshId(), Change.CREATE, "keep-on-failure")
        try {
            Room.databaseBuilder(context, DiaryDb::class.java, name).build().whileOpen {
                it.dao().saveOp(op)
            }
            val original = file.readBytes()
            assertTrue(staging.mkdir())
            assertTrue(runCatching { protectDatabase(file, freshId(), true) }.isFailure)
            assertTrue(staging.isDirectory)
            assertTrue(staging.delete())
            assertTrue(runCatching { protectDatabase(file, "", true) }.isFailure)
            assertFalse(staging.exists())
            assertArrayEquals(original, file.readBytes())
        } finally {
            staging.delete()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun encryptsRoomAndPreservesQueueAndDraftAfterFailedUnlock() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "test-${freshId()}.db"
        val file = context.getDatabasePath(name)
        val password = freshId()
        fun builder() = Room.databaseBuilder(context, DiaryDb::class.java, name)
        fun open(secret: String) = builder().openHelperFactory(protectedFactory(secret)).build()
        val op = Operation(freshId(), freshId(), Change.CREATE, "private-offline-operation")
        val draft = WalkDraft(op.profile, freshId(), 123456789L)
        try {
            builder().build().whileOpen { old ->
                old.dao().saveOp(op)
                old.dao().saveWalk(draft)
            }
            assertTrue(file.readBytes().decodeToString().contains(op.body))
            protectDatabase(file, password, migrate = true)
            val bytes = file.readBytes()
            assertFalse(bytes.decodeToString().contains(op.body))
            assertFalse(bytes.decodeToString().contains(draft.id))
            assertTrue(runCatching {
                open(freshId()).whileOpen { it.dao().operations(op.profile) }
            }.isFailure)
            assertArrayEquals(bytes, file.readBytes())
            protectDatabase(file, password, migrate = true)
            open(password).whileOpen {
                assertEquals(listOf(op), it.dao().operations(op.profile))
                assertEquals(draft, it.dao().walk(op.profile))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
