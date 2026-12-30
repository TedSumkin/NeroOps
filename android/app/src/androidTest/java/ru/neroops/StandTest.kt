package ru.neroops

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.*
import ru.neroops.feature.localSummary

internal const val STAND_ORIGIN = "https://127.0.0.1:18443"

internal fun standPassword(): String {
    val assets = InstrumentationRegistry.getInstrumentation().context.assets
    assumeTrue(
        "Use the isolated HTTPS integration environment",
        "stand.txt" in assets.list("").orEmpty(),
    )
    return assets.open("stand.txt").bufferedReader().use { it.readText() }
}

@RunWith(AndroidJUnit4::class)
class StandTest {
    @Test
    fun reportMatchesLocalCalendarAndCountsEpisodesInsteadOfEvents() = runBlocking {
        val api = service(STAND_ORIGIN, "tester", standPassword())
        val bootstrap = api.connect()
        val instrument = InstrumentationRegistry.getInstrumentation()
        val sample =
            instrument.context.assets.open("diary.json").bufferedReader().use {
                wire.decodeFromString<Bootstrap>(it.readText())
            }
        val day = LocalDate.of(2047, 8, 8)
        val zone = ZoneId.of(bootstrap.timezone)
        val saved = mutableListOf<Entry>()
        try {
            for ((type, hour) in
                listOf("feeding" to 0, "symptom" to 1, "feeding" to 6, "feeding" to 12)) {
                val fixture = sample.recent_entries.single { it.type == type }
                val time = day.atTime(hour, 30).atZone(zone).toInstant()
                val item =
                    fixture.copy(
                        id = freshId(),
                        pet_id = bootstrap.pet.id,
                        occurred_at = time.toString(),
                    )
                saved += api.create(item.creation()).checkedBody()
            }
            val from = day.toString()
            val to = day.plusDays(2).toString()
            val local = localSummary(saved, day, day.plusDays(2), zone)
            assertEquals(local, api.summary(from, to).checkedBody())
            val report = api.report(from, to).checkedBody()
            assertEquals(2, report.comparison.current.symptom_free_days)
            assertEquals(3, report.comparison.current.total_symptom_episodes)
            assertEquals(3, report.comparison.previous.symptom_free_days)
            assertEquals(-1.0 / 3.0, report.comparison.symptom_free_day_share.absolute, 0.00001)
            val food = report.food_associations.single()
            assertEquals(3, food.feeding_count)
            assertEquals(1, food.feedings_followed_by_symptom)
            assertEquals(1.0, food.median_latency_hours!!, 0.001)
            assertEquals(mapOf("ears" to 3), food.symptom_counts)
        } finally {
            for (item in saved) api.remove(item.id, "\"1\"").checkStatus()
        }
    }

    @Test
    fun keyLossAndPasswordChangePreservePendingNotesUntilSameAccountReauthenticates() =
        runBlocking {
            val password = standPassword()
            val app =
                InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                    as NeroApp
            app.ready.await()
            val store = app.store
            val api = service(STAND_ORIGIN, "tester", password)
            val bootstrap = api.connect()
            val p = profileKey(STAND_ORIGIN, "tester", bootstrap.pet.id)
            val local = note("После смены пароля").copy(pet_id = bootstrap.pet.id)
            suspend fun worker(secret: String, create: Boolean) {
                val profile = Profile.from(STAND_ORIGIN, "tester", Vault.seal(p, secret), bootstrap)
                store.activate(profile, bootstrap)
                if (create) {
                    store.create(p, local)
                    Vault.forget(p)
                }
                SyncWork.enqueue(app, p)
                withTimeout(30_000) {
                    while (
                        store.current(profile).secret != null && store.dao.pendingCount(p) != 0
                    ) delay(100)
                }
            }
            try {
                worker(password, true)
                assertEquals(local, store.dao.row(p, local.id)?.entry())
                assertEquals(1, store.dao.pendingCount(p))
                worker("invalid", false)
                assertNull(store.dao.active()?.secret)
                assertEquals(1, store.dao.pendingCount(p))
                assertEquals(404, api.entry(local.id).code())
                worker(password, false)
                assertEquals(0, store.dao.pendingCount(p))
                assertEquals(local.note, api.entry(local.id).checkedBody().note)
            } finally {
                SyncWork.pause(app, p)
                store.dao.pauseAll()
                api.find(local.id)?.let { api.remove(it.id, "\"1\"").checkStatus() }
                store.dao.removeGroup(p, local.id)
                store.dao.removeEntry(p, local.id)
                Vault.forget(p)
            }
        }

    @Test
    fun explicitTimeOffsetsFromExportAndPwaRepresentTheSameInstant() {
        val event = note()
        assertEquals(event.instant, event.copy(occurred_at = "2026-12-29T21:30:00+00:00").instant)
        assertEquals(event.instant, event.copy(occurred_at = "2026-12-30T00:30:00+03:00").instant)
    }

    @Test
    fun realHttpsAuthenticationAndWorkerRecoverAnOrphanedEnqueue() = runBlocking {
        val password = standPassword()
        val app =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NeroApp
        app.ready.await()
        val store = app.store
        val api = service(STAND_ORIGIN, "tester", password)
        assertEquals(401, service(STAND_ORIGIN, "tester", "invalid").health().code())
        val bootstrap = api.connect()
        assertTrue(bootstrap.writable)
        val p = profileKey(STAND_ORIGIN, "tester", bootstrap.pet.id)
        val profile = Profile.from(STAND_ORIGIN, "tester", Vault.seal(p, password), bootstrap)
        store.activate(profile, bootstrap)
        val local = note("Фоновая отправка").copy(pet_id = bootstrap.pet.id)
        val photo =
            app.files.copy(p, local.id, "stand.png", "image/png", "png bytes".byteInputStream())
        try {
            store.create(p, local, listOf(photo))
            assertEquals(2, store.dao.operations(p).size)
            SyncWork.enqueue(app, p)
            withTimeout(60_000) {
                while (
                    store.dao.pendingCount(p) != 0 || store.dao.active()?.lastFull == null
                ) delay(200)
            }
            val remote = api.entry(local.id).checkedBody()
            assertEquals(photo.sha, remote.attachments.single().sha256)
            assertEquals(local.note, remote.note)
            assertEquals(1, api.ids().checkedBody().count { it == local.id })
            assertTrue(runCatching { app.files.checked(photo) }.isFailure)
            val archive = downloadArchive(app.cacheDir.resolve("exports"), api, profile.petId)
            try {
                assertTrue(verifyExport(archive, profile.petId) >= 1)
            } finally {
                archive.delete()
            }
            api.remove(local.id, "\"${remote.version}\"").checkStatus()
        } finally {
            SyncWork.pause(app, p)
            store.dao.pauseAll()
            Vault.forget(p)
        }
        Unit
    }
}
