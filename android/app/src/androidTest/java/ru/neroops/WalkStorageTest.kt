package ru.neroops

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.neroops.data.local.*
import ru.neroops.data.remote.*

@RunWith(AndroidJUnit4::class)
class WalkStorageTest {
    @Test
    fun persistsBothTapsAndQueuesExactlyOnceForTheActiveProfile() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = "walk-${freshId()}.db"
        suspend fun open(block: suspend (DiaryDb) -> Unit) {
            val room = Room.databaseBuilder(context, DiaryDb::class.java, db).build()
            try {
                block(room)
            } finally {
                room.close()
            }
        }
        val p = Profile.from("https://127.0.0.1:18443", "tester", "sealed", diary())
        val other = Profile.from("https://127.0.0.1:18443", "other", "sealed", diary())
        try {
            open { room ->
                val store = Store(room)
                store.activate(p, diary())
                store.startWalk(p, 10000)
                assertTrue(runCatching { store.startWalk(p, 20000) }.isFailure)
                assertTrue(store.dao.entries(p.id).isEmpty())
            }
            open { room ->
                val store = Store(room)
                val active = store.dao.watchWalk(p.id).first()!!
                assertEquals(10000L, active.started)
                store.stopWalk(p, active, 201000)
                assertTrue(runCatching { store.stopWalk(p, active, 230000) }.isFailure)
                store.activate(other, diary())
                assertNull(store.dao.watchWalk(other.id).first())
                assertTrue(runCatching { store.discardWalk(other, active) }.isFailure)
            }
            open { room ->
                val store = Store(room)
                val stopped = store.dao.watchWalk(p.id).first()!!
                assertEquals(201000L, stopped.ended)
                assertTrue(runCatching { store.saveWalk(p, stopped, 4) }.isFailure)
                store.activate(p, diary())
                assertTrue(runCatching { store.saveWalk(p, stopped, 0) }.isFailure)
                assertEquals(stopped, store.dao.watchWalk(p.id).first())
                store.saveWalk(p, stopped, 4)
                assertNull(store.dao.watchWalk(p.id).first())
                assertTrue(runCatching { store.saveWalk(p, stopped, 4) }.isFailure)
                val entry = store.dao.entries(p.id).single().entry()
                assertEquals(stopped.entry(p.petId, 4), entry)
                val op = store.dao.operations(p.id).single()
                assertEquals(Change.CREATE, op.kind)
                assertEquals(entry, wire.decodeFromString<Entry>(op.body))
            }
        } finally {
            context.deleteDatabase(db)
        }
    }
}
