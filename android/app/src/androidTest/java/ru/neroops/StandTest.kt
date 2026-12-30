package ru.neroops

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.*

internal const val STAND_ORIGIN = "https://127.0.0.1:18443"
internal fun standPassword(): String {
    val assets = InstrumentationRegistry.getInstrumentation().context.assets
    assumeTrue("Use the isolated HTTPS integration environment", "stand.txt" in assets.list("").orEmpty())
    return assets.open("stand.txt").bufferedReader().use { it.readText() }
}

@RunWith(AndroidJUnit4::class)
class StandTest {
    @Test fun explicitTimeOffsetsFromExportAndPwaRepresentTheSameInstant() {
        val event = note()
        assertEquals(event.instant, event.copy(occurred_at = "2026-12-29T21:30:00+00:00").instant)
        assertEquals(event.instant, event.copy(occurred_at = "2026-12-30T00:30:00+03:00").instant)
    }

    @Test fun realHttpsAuthenticationAndWorkerRecoverAnOrphanedEnqueue() = runBlocking {
        val password = standPassword()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NeroApp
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
        val photo = app.files.copy(p, local.id, "stand.png", "image/png", "png bytes".byteInputStream())
        try {
            store.create(p, local, listOf(photo))
            assertEquals(2, store.dao.operations(p).size)
            SyncWork.enqueue(app, p)
            withTimeout(60_000) {
                while (store.dao.pendingCount(p) != 0 || store.dao.active()?.lastFull == null) delay(200)
            }
            val remote = api.entry(local.id).checkedBody()
            assertEquals(photo.sha, remote.attachments.single().sha256)
            assertEquals(local.note, remote.note)
            assertEquals(1, api.ids().checkedBody().count { it == local.id })
            assertTrue(runCatching { app.files.checked(photo) }.isFailure)
            val archive = downloadArchive(app.cacheDir.resolve("exports"), api, profile.petId)
            try {
                assertTrue(verifyExport(archive, profile.petId) >= 1)
            } finally { archive.delete() }
            api.remove(local.id, "\"${remote.version}\"").checkStatus()
        } finally {
            SyncWork.pause(app, p)
            store.dao.pauseAll()
            Vault.forget(p)
        }
        Unit
    }
}
