package ru.neroops

import androidx.core.content.pm.PackageInfoCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.SyncEngine

/** Runs under the signed test APK only, never bundled into the application. */
@RunWith(AndroidJUnit4::class)
class UpgradeTest {
    // Read the installed package rather than a constant inlined when
    // compiling the test driver for the previous version.
    @Suppress("DEPRECATION")
    private fun installedCode() =
        PackageInfoCompat.getLongVersionCode(app.packageManager.getPackageInfo(app.packageName, 0))

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app
        get() = instrumentation.targetContext.applicationContext as NeroApp

    private val store
        get() = app.store

    private fun testApi(password: String): DiaryApi {
        val ca =
            instrumentation.context.assets.open("stand_ca.pem").use {
                CertificateFactory.getInstance("X.509").generateCertificate(it)
            }
        val store =
            KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("stand", ca)
            }
        val manager =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(store) }
                .trustManagers
                .filterIsInstance<X509TrustManager>()
                .single()
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
        val http = OkHttpClient.Builder().sslSocketFactory(context.socketFactory, manager).build()
        return service(STAND_ORIGIN, "tester", password, http)
    }

    @Test
    fun initialize() = runBlocking {
        app.ready.await()
        assertTrue(installedCode() > 0)
        assertNull(store.dao.active())
        val password = standPassword()
        val bad = runCatching {
            service(STAND_ORIGIN, "tester", password).health()
        }
            .exceptionOrNull()
        assertTrue("Release must reject the development CA", bad is SSLException)
        val remote = testApi(password).connect()
        val p = profileKey(STAND_ORIGIN, "tester", remote.pet.id)
        store.activate(
            Profile.from(STAND_ORIGIN, "tester", Vault.seal(p, password), remote),
            remote,
        )
        Unit
    }

    @Test
    fun offlineCreate() = runBlocking {
        app.ready.await()
        assertEquals(0, store.dao.pendingCount(requireNotNull(store.dao.active()).id))
        val profile = requireNotNull(store.dao.active())
        assertEquals(STAND_ORIGIN, profile.address)
        val item = note("Обновление A → B").copy(pet_id = profile.petId)
        val file =
            app.files.copy(
                profile.id,
                item.id,
                "upgrade.pdf",
                "application/pdf",
                "%PDF-1.4 test attachment\n%%EOF".byteInputStream(),
            )
        store.create(profile.id, item, listOf(file))
        val queue = store.dao.operations(profile.id)
        assertEquals(2, queue.size)
        // Remember the observed UUIDs in a separate test-only file so B must
        // actually recover exactly the same database objects, not fresh ones.
        app.noBackupFilesDir
            .resolve("upgrade-test")
            .writeText(
                listOf(item.id, file.id, file.sha, queue[0].id, queue[1].id, installedCode())
                    .joinToString("\n")
            )
    }

    @Test
    fun offlineCheck() = runBlocking {
        app.ready.await()
        val observed = app.noBackupFilesDir.resolve("upgrade-test").readLines()
        assertTrue(installedCode() > (observed.getOrNull(5)?.toLong() ?: 1L))
        val profile = requireNotNull(store.dao.active())
        assertEquals(STAND_ORIGIN, profile.address)
        val (entry, fid, sha, first, second) = observed
        val queue = store.dao.operations(profile.id)
        assertEquals(listOf(first, second), queue.map { it.id })
        assertEquals(first, queue.last().afterId)
        assertEquals("Обновление A → B", store.dao.row(profile.id, entry)?.entry()?.note)
        val file = requireNotNull(store.dao.file(profile.id, fid))
        assertEquals(sha, file.sha)
        assertTrue(app.files.checked(file).isFile)
        assertFalse(app.files.checked(file).readBytes().decodeToString().contains("test attachment"))
        val db = app.getDatabasePath("neroops.db")
        assertTrue(db.isFile)
        assertFalse(db.readBytes().decodeToString().startsWith("SQLite format 3"))
        assertFalse(db.readBytes().decodeToString().contains("Обновление A → B"))
        assertTrue(standPassword() == Vault.open(profile.id, checkNotNull(profile.secret)))
    }

    @Test
    fun resumeAndVerify() = runBlocking {
        app.ready.await()
        val profile = requireNotNull(store.dao.active())
        assertEquals(STAND_ORIGIN, profile.address)
        val (entry, fid, sha) = app.noBackupFilesDir.resolve("upgrade-test").readLines()
        val api = testApi(Vault.open(profile.id, checkNotNull(profile.secret)))
        assertEquals(404, api.entry(entry).code())
        store.resume(profile)
        val sync = SyncEngine(store, app.files)
        sync.run(profile, api)
        sync.run(profile, api)
        assertEquals(0, store.dao.pendingCount(profile.id))
        assertEquals(1, api.ids().checkedBody().count { it == entry })
        val saved = api.entry(entry).checkedBody()
        assertEquals(fid, saved.attachments.single().id)
        assertEquals(sha, saved.attachments.single().sha256)
        assertEquals(
            sha,
            api.file(fid).checkedBody().use { it.byteStream().digestTo(Discard, MAX_BYTES).second },
        )
        api.remove(entry, "\"${saved.version}\"").checkStatus()
    }
}
