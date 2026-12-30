package ru.neroops

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.*
import ru.neroops.feature.*

@RunWith(AndroidJUnit4::class)
class InteropTest {
    @Test
    fun everyKindRoundTripsFromRoomToTheSharedApi() = runBlocking {
        val password = standPassword()
        val mode = InstrumentationRegistry.getArguments().getString("client")
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as NeroApp
        app.ready.await()
        val store = app.store
        val sample =
            instrument.context.assets.open("diary.json").bufferedReader().use {
                wire.decodeFromString<Bootstrap>(it.readText())
            }
        val api = service(STAND_ORIGIN, "tester", password)
        val bootstrap = api.connect()
        val p = profileKey(STAND_ORIGIN, "tester", bootstrap.pet.id)
        val profile = Profile.from(STAND_ORIGIN, "tester", Vault.seal(p, password), bootstrap)
        val engine = SyncEngine(store, app.files)
        store.activate(profile, bootstrap)
        try {
            if (mode == "compete") {
                // Chrome still has the original editor open. Commit a real
                // second version on the phone before the browser sends PATCH.
                engine.run(profile, api)
                val before =
                    store.dao
                        .entries(p)
                        .map { it.entry() }
                        .single { it.note == "Android · vet_visit" }
                assertEquals(1L, before.version)
                store.change(p, before.copy(note = "Android · vet_visit · 2"), Change.EDIT)
                engine.run(profile, api)
                assertEquals(0, store.dao.pendingCount(p))
                assertEquals(2L, store.dao.row(p, before.id)!!.entry().version)
                return@runBlocking
            }
            if (mode == "finish") {
                // Chrome has now saved version 3 while Room still has 2.
                // The stale local edit must remain available alongside the server variant.
                val before =
                    store.dao
                        .entries(p)
                        .map { it.entry() }
                        .single { it.note == "Android · vet_visit · 2" }
                val draft = before.copy(note = "Android · несохранённая правка")
                store.change(p, draft, Change.EDIT)
                engine.run(profile, api)
                val conflict = store.dao.operations(p).single()
                assertEquals(Phase.CONFLICT, conflict.phase)
                assertEquals(draft, store.dao.row(p, before.id)!!.entry())
                val server = wire.decodeFromString<Entry>(requireNotNull(conflict.remote))
                assertEquals(before.id, server.id)
                assertEquals(3L, server.version)
                assertEquals("Android · vet_visit · 3", server.note)
                assertEquals(before.instant, server.instant)
                assertEquals(before.payload, server.payload)
                store.resolve(profile, conflict, server)
            } else {
                for ((index, fixture) in sample.recent_entries.withIndex()) {
                    val type = fixture.type
                    val fields = formValues(type, fixture.payload)
                    val time =
                        Instant.now()
                            .truncatedTo(ChronoUnit.MINUTES)
                            .minusSeconds(index * 1200L)
                            .plusMillis(31123)
                    val draft =
                        Entry(
                            freshId(),
                            profile.petId,
                            type,
                            time.toString(),
                            "Android · $type",
                            buildPayload(type, fields),
                        )
                    store.create(p, draft)
                }
            }
            engine.run(profile, api)
            val entries = store.dao.entries(p).map { it.entry() }
            assertEquals(0, store.dao.pendingCount(p))
            val prefixes = if (mode == "finish") listOf("Android", "Chrome") else listOf("Android")
            for (prefix in prefixes) {
                val rows = entries.filter { it.note?.startsWith("$prefix · ") == true }
                assertEquals(9, rows.size)
                for (fixture in sample.recent_entries) {
                    val item = rows.single { it.type == fixture.type }
                    assertTrue(
                        fixture.type,
                        sameContent(item, item.copy(payload = fixture.payload)),
                    )
                    assertTrue(item.version >= 1)
                }
            }
            if (mode != "start") {
                for (entry in entries.filter { it.note?.substringBefore(" · ") in prefixes }) {
                    api.remove(entry.id, "\"${entry.version}\"").checkStatus()
                }
            }
        } finally {
            if (mode != "start" && mode != "compete") {
                store.dao.pauseAll()
                Vault.forget(p)
            }
        }
    }
}
