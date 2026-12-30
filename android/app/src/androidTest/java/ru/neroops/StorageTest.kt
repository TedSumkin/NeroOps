package ru.neroops

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.neroops.data.local.*
import ru.neroops.data.remote.*

internal val petId = "d7ac0712-1623-46af-a563-59be91a6d740"
internal val profileId = profileKey("https://127.0.0.1:18443", "tester", petId)

internal fun diary() =
    Bootstrap(
        Pet(petId, "Неро", version = 1),
        emptyList(),
        emptyList(),
        revision = 0,
        capabilities = Capabilities(true, true),
    )

internal fun note(message: String = "Из очереди") =
    Entry(
        UUID.randomUUID().toString(),
        petId,
        "note",
        "2026-12-29T21:30:00Z",
        message,
    )

@RunWith(AndroidJUnit4::class)
class StorageTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun queueAndFilesSurviveDatabaseReopenAndAreProfileScoped() = runBlocking {
        val database = "test-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, DiaryDb::class.java, database).build()
        val item = note()
        val local =
            PendingFile(
                profileId,
                UUID.randomUUID().toString(),
                item.id,
                "img.png",
                "image/png",
                2,
                "a".repeat(64),
            )
        val profile = Profile.from("https://127.0.0.1:18443", "tester", "cipher", diary())
        val other = Profile.from("https://127.0.0.1:18443", "other", "different", diary())
        val first = open()
        try {
            val store = Store(first)
            store.activate(profile, diary())
            store.create(profileId, item, listOf(local))
            assertTrue(runCatching { store.create(profileId, item, listOf(local)) }.isFailure)
            val op = first.dao().operations(profileId).first()
            first.dao().saveOp(op.copy(phase = Phase.SENDING, attempts = 1))
            store.activate(other, diary())
            assertTrue(first.dao().operations(other.id).isEmpty())
            assertNull(first.dao().row(other.id, item.id))
            assertNull(first.dao().file(other.id, local.id))
        } finally {
            first.close()
        }
        val second = open()
        try {
            assertEquals(other.id, second.dao().active()?.id)
            assertEquals(item, second.dao().row(profileId, item.id)?.entry())
            val queue = second.dao().operations(profileId)
            assertEquals(2, queue.size)
            assertEquals(Phase.SENDING, queue.first().phase)
            assertEquals(queue.first().id, queue.last().afterId)
            assertEquals(local, second.dao().file(profileId, local.id))
            val restored = profile.copy(session = UUID.randomUUID().toString())
            val store = Store(second)
            store.activate(restored, diary())
            store.confirm(restored, queue.first(), item.copy(version = 1))
            val remaining = second.dao().operations(profileId).single()
            assertNull(remaining.afterId)
            assertEquals(1L, remaining.baseVersion)
            assertEquals(1L, second.dao().row(profileId, item.id)!!.entry().version)
        } finally {
            second.close()
            context.deleteDatabase(database)
        }
        Unit
    }

    @Test
    fun keystoreSealsIndependentPasswordsAndLosingOneKeyPreservesOther() {
        val keyA = UUID.randomUUID().toString()
        val keyB = UUID.randomUUID().toString()
        try {
            val cipherA = Vault.seal(keyA, "Первый пароль")
            val cipherB = Vault.seal(keyB, "Второй пароль")
            assertFalse(cipherA.contains("пароль"))
            assertEquals("Первый пароль", Vault.open(keyA, cipherA))
            assertTrue(runCatching { Vault.open(keyB, cipherA) }.isFailure)
            Vault.forget(keyA)
            assertTrue(runCatching { Vault.open(keyA, cipherA) }.isFailure)
            assertEquals("Второй пароль", Vault.open(keyB, cipherB))
        } finally {
            Vault.forget(keyA)
            Vault.forget(keyB)
        }
    }
}
