package ru.neroops

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.Headers.Companion.headersOf
import okhttp3.MultipartBody
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.Response
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.*

private fun <T> errorResponse(status: Int) =
    Response.error<T>(status, "test proxy".toResponseBody())

private open class Server : DiaryApi {
    val entries = linkedMapOf<String, Entry>()
    var revision = 0L
    var caps: Capabilities? = Capabilities(true, true)
    var creates = 0
    var status = 200

    override suspend fun exercises(): Response<List<Exercise>> = error("unexpected catalogue")

    override suspend fun addExercise(draft: ExerciseDraft): Response<Exercise> = error("unexpected create")

    override suspend fun updateExercise(id: String, etag: String, draft: ExerciseDraft): Response<Exercise> = error("unexpected edit")

    override suspend fun removeExercise(id: String, etag: String): Response<Unit> = error("unexpected delete")

    override suspend fun health() = Response.success(Health("ok"))

    override suspend fun bootstrap(): Response<Bootstrap> =
        if (status == 200)
            Response.success(
                diary()
                    .copy(
                        revision = revision,
                        capabilities = caps,
                        recent_entries = entries.values.take(100),
                    )
            )
        else errorResponse(status)

    override suspend fun page(limit: Int, offset: Int): Response<Page> =
        Response.success(
            Page(entries.values.drop(offset).take(limit), entries.size, limit, offset, revision)
        )

    override suspend fun ids() =
        Response.success(entries.keys.toList(), headersOf("X-Diary-Revision", "$revision"))

    override suspend fun entry(id: String) =
        entries[id]?.let { Response.success(it) } ?: errorResponse(404)

    override suspend fun create(fields: EntryCreate): Response<Entry> {
        creates++
        if (fields.note == "invalid") return errorResponse(422)
        val item =
            Entry(
                fields.id,
                fields.pet_id,
                fields.type,
                fields.occurred_at,
                fields.note,
                fields.payload,
                1,
            )
        entries[item.id] = item
        revision++
        return Response.success(item)
    }

    override suspend fun edit(id: String, etag: String, fields: EntryChanges): Response<Entry> =
        errorResponse(412)

    override suspend fun editPet(etag: String, fields: PetChanges): Response<Pet> =
        errorResponse(412)

    override suspend fun remove(id: String, etag: String): Response<Unit> =
        error("unexpected delete")

    override suspend fun upload(
        id: String,
        etag: String,
        attachment: String,
        file: MultipartBody.Part,
    ): Response<Attachment> = error("unexpected upload")

    override suspend fun file(id: String): Response<ResponseBody> = error("unexpected file read")

    override suspend fun removeFile(id: String, etag: String): Response<Unit> =
        error("unexpected file delete")

    override suspend fun summary(from: String, to: String): Response<Summary> =
        error("unexpected report")

    override suspend fun report(from: String, to: String): Response<Report> =
        error("unexpected report")

    override suspend fun export(): Response<ResponseBody> = error("unexpected export")
}

@RunWith(AndroidJUnit4::class)
class SyncTest {
    private val profile = Profile.from("https://127.0.0.1:18443", "tester", "encrypted", diary())
    private val p = profile.id
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun scenario(test: suspend (Store, PrivateFiles, SyncEngine) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, DiaryDb::class.java).build()
        val dir = File(context.cacheDir, freshId())
        try {
            val store = Store(db)
            store.activate(profile, diary())
            val files = PrivateFiles(dir, javax.crypto.KeyGenerator.getInstance("AES").generateKey())
            test(store, files, SyncEngine(store, files))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectedSessionKeepsQueuedWorkAndCannotInvalidateTheNextLogin() = scenario { store, _, _ ->
        val one = profile.copy(secret = "mail:2147483647:sealed")
        store.activate(one, diary())
        val local = note()
        store.create(p, local)
        val next = one.copy(session = freshId())
        store.activate(next, diary())
        store.rejectEmailSession(one)
        assertEquals(next.session, store.dao.active()?.session)
        store.rejectEmailSession(next)
        assertNull(store.dao.active())
        assertNull(store.dao.profile(p)?.secret)
        assertEquals(local, store.dao.entries(p).single().entry())
        assertEquals(1, store.dao.pendingCount(p))
    }

    @Test
    fun paginationRestartsOnceAndKeepsFullSnapshotAndLocalChangesOnFailure() =
        scenario { store, _, engine ->
            var firstPage = 0
            var failBoth = false
            val server =
                object : Server() {
                    override suspend fun page(limit: Int, offset: Int): Response<Page> {
                        if (offset == 0) firstPage++
                        if (offset > 0 && (failBoth || firstPage == 1)) revision++
                        return super.page(limit, offset)
                    }
                }
            repeat(201) {
                val item = note("$it").copy(version = 1)
                server.entries[item.id] = item
            }
            engine.history(profile, server)
            assertEquals(2, firstPage)
            assertEquals(201, store.dao.entries(p).size)
            val local = note()
            store.create(p, local)
            server.entries.remove(server.entries.keys.first())
            val replacement = note("replacement").copy(version = 1)
            server.entries[replacement.id] = replacement
            failBoth = true
            assertTrue(runCatching { engine.history(profile, server) }.isFailure)
            assertEquals(4, firstPage)
            assertNull(store.dao.row(p, replacement.id))
            assertEquals(202, store.dao.entries(p).size)
            assertTrue(store.dao.stagedIds(p).isEmpty())
            server.entries.clear()
            failBoth = false
            engine.history(profile, server)
            assertEquals(local, store.dao.entries(p).single().entry())
        }

    @Test
    fun blockedOrLegacySessionDoesNotSendButValidReentryDrainsFortyIndependentChanges() =
        scenario { store, _, engine ->
            val server = Server()
            val bad = note("invalid")
            store.create(p, bad)
            repeat(40) { store.create(p, note("$it")) }
            server.status = 401
            engine.run(profile, server)
            assertEquals(41, store.dao.pendingCount(p))
            assertTrue(store.dao.active()!!.halted)
            assertNull(store.dao.active()!!.secret)
            val next = profile.copy(session = freshId())
            store.activate(next, diary())
            server.status = 200
            server.caps = null
            engine.run(next, server)
            assertFalse(store.dao.active()!!.writable)
            assertEquals(0, server.creates)
            server.caps = Capabilities(true, true)
            engine.run(next, server)
            assertEquals(40, server.entries.size)
            assertEquals(Phase.INVALID, store.dao.operations(p).single().phase)
            assertEquals(bad, store.dao.row(p, bad.id)?.entry())
            val rejected = store.dao.operations(p).single()
            store.correct(next, rejected, bad.copy(note = "исправлено"))
            assertNotEquals(rejected.id, store.dao.operations(p).single().id)
            engine.run(next, server)
            assertEquals(41, server.entries.size)
            assertEquals(0, store.dao.pendingCount(p))
        }

    @Test
    fun serverReadOnlyModeDoesNotScheduleExpiredWriteRetries() = scenario { store, _, engine ->
        val server = Server()
        store.create(p, note())
        val expired = System.currentTimeMillis() - 1000
        val queued = store.dao.operations(p).single().copy(phase = Phase.RETRY, retryAt = expired)
        store.dao.saveOp(queued)
        assertEquals(expired, store.dao.nextSyncAt(store.current(profile)))
        server.caps = Capabilities(true, false)
        engine.run(profile, server)
        val readOnly = store.current(profile)
        assertFalse(readOnly.writable)
        assertNull(store.dao.nextSyncAt(readOnly))
        assertEquals(queued, store.dao.operations(p).single())
        val readRetry = expired + 120_000
        assertEquals(readRetry, store.dao.nextSyncAt(readOnly.copy(retryAt = readRetry)))
        server.caps = Capabilities(true, true)
        engine.run(profile, server)
        assertEquals(1, server.creates)
        assertTrue(store.dao.operations(p).isEmpty())
    }

    @Test
    fun refreshRecoversMissingComparisonAfterAProfileConflict() = scenario { store, _, engine ->
        val draft = profile.pet().copy(name = "С телефона")
        val remote = profile.pet().copy(name = "Из браузера", version = 2)
        var comparisonUnavailable = true
        var patchRejected = false
        val server =
            object : Server() {
                override suspend fun bootstrap(): Response<Bootstrap> {
                    if (patchRejected && comparisonUnavailable) throw IOException("no response")
                    return Response.success(
                        checkNotNull(super.bootstrap().body()).copy(pet = remote)
                    )
                }

                override suspend fun editPet(etag: String, fields: PetChanges): Response<Pet> {
                    patchRejected = true
                    return errorResponse(412)
                }
            }
        store.changePet(p, draft)
        engine.run(profile, server)
        val conflict = store.dao.operations(p).single()
        assertEquals(Phase.CONFLICT, conflict.phase)
        assertNull(conflict.remote)
        comparisonUnavailable = false
        engine.run(profile, server)
        val reviewed = store.dao.operations(p).single()
        assertEquals(conflict.copy(remote = wire.encodeToString(remote)), reviewed)
        assertEquals(draft, store.current(profile).pet())
        store.resolvePet(profile, reviewed, remote, draft.copy(version = remote.version))
        assertEquals(remote.version, store.dao.operations(p).single().baseVersion)
    }

    @Test
    fun staleProfileCannotPublishOrPrune() = scenario { store, _, engine ->
        val other = Profile.from(profile.address, "other", "encrypted", diary())
        val server =
            object : Server() {
                override suspend fun ids(): Response<List<String>> {
                    store.activate(other, diary())
                    return super.ids()
                }
            }
        val old = note().copy(version = 1)
        store.dao.saveEntry(old.row(p))
        assertTrue(runCatching { engine.history(profile, server) }.isFailure)
        assertEquals(other.id, store.dao.active()?.id)
        assertEquals(old, store.dao.row(p, old.id)?.entry())
        assertTrue(store.dao.entries(other.id).isEmpty())
    }

    @Test
    fun refreshWhileEditingKeepsBothVariantsAndBlocksDependentFiles() =
        scenario { store, files, engine ->
            val local = note("пока форма открыта").copy(version = 2)
            val remote = local.copy(version = 3, note = "правка в браузере")
            val file =
                files.copy(
                    p,
                    local.id,
                    "draft.pdf",
                    "application/pdf",
                    "document".byteInputStream(),
                )
            val server = Server()
            server.entries[local.id] = remote
            engine.history(profile, server)
            store.change(p, local, Change.EDIT, listOf(file))
            engine.run(profile, server)
            val ops = store.dao.operations(p)
            assertEquals(2, ops.size)
            assertEquals(Phase.CONFLICT, ops.first().phase)
            assertEquals(0, ops.first().attempts)
            assertEquals(ops.first().id, ops.last().afterId)
            assertEquals(remote, wire.decodeFromString<Entry>(ops.first().remote!!))
            assertEquals(local, store.dao.row(p, local.id)?.entry())
            assertEquals(file, store.dao.file(p, file.id))
            assertEquals(listOf(file), store.resolve(profile, ops.first(), remote))
            assertEquals(remote, store.dao.row(p, local.id)?.entry())
            assertEquals(0, store.dao.pendingCount(p))
        }

    @Test
    fun deletionDuringEditNeedsExplicitNewUuid() = scenario { store, _, engine ->
        val local = note().copy(version = 4)
        val server = Server()
        store.dao.saveEntry(local.row(p))
        engine.history(profile, server)
        store.change(p, local, Change.EDIT)
        engine.run(profile, server)
        val op = store.dao.operations(p).single()
        assertEquals(Phase.CONFLICT, op.phase)
        assertNull(op.remote)
        assertEquals(0, server.creates)
        val copy = local.copy(id = freshId(), version = 0)
        store.resolve(profile, op, null, copy)
        engine.run(profile, server)
        assertEquals(listOf(copy.id), server.entries.keys.toList())
    }

    @Test
    fun profileRefreshWhileEditingRetainsTheNewerServerFields() = scenario { store, _, _ ->
        val local = profile.pet().copy(name = "С телефона")
        val remote = local.copy(name = "На сервере", version = 2)
        store.setCapabilities(profile, diary().copy(pet = remote))
        store.changePet(p, local)
        val op = store.dao.operations(p).single()
        assertEquals(Phase.CONFLICT, op.phase)
        assertEquals(remote, wire.decodeFromString<Pet>(op.remote!!))
        assertEquals(local, store.current(profile).pet())
        store.resolvePet(profile, op, remote, local.copy(version = remote.version))
        val merged = store.dao.operations(p).single()
        assertEquals(Phase.PENDING, merged.phase)
        assertEquals(remote.version, merged.baseVersion)
    }

    @Test
    fun retryAfterBlocksManualRefreshAndNewWorkAcrossLogin() = scenario { store, _, engine ->
        var calls = 0
        val server =
            object : Server() {
                override suspend fun bootstrap(): Response<Bootstrap> {
                    calls++
                    if (calls == 1) throw ApiProblem(Action.RETRY, "rate limit", 429, "120")
                    return super.bootstrap()
                }
            }
        val before = System.currentTimeMillis()
        engine.run(profile, server)
        store.resume(profile)
        store.create(p, note())
        engine.run(profile, server)
        val second = profile.copy(session = freshId())
        store.activate(second, diary())
        engine.run(second, server)
        assertEquals(1, calls)
        assertTrue(store.current(second).retryAt >= before + 120_000)
        assertEquals(1, store.dao.pendingCount(p))
    }

    @Test
    fun incompleteHistoryAndDuplicateIdsCannotReplacePreviousSnapshot() =
        scenario { store, _, engine ->
            val preserved = note("вчера").copy(version = 1)
            store.dao.saveEntry(preserved.row(p))
            val duplicate = note("новая").copy(version = 1)
            var attempts = 0
            val server =
                object : Server() {
                    override suspend fun page(limit: Int, offset: Int): Response<Page> {
                        attempts++
                        return Response.success(
                            Page(listOf(duplicate, duplicate), 2, limit, offset, 3L)
                        )
                    }
                }
            assertTrue(runCatching { engine.history(profile, server) }.isFailure)
            assertEquals(2, attempts)
            assertEquals(listOf(preserved), store.dao.entries(p).map { it.entry() })
            assertTrue(store.dao.stagedIds(p).isEmpty())
        }

    @Test
    fun sixthFileRollsBackTheEntryAndWholeQueue() = scenario { store, files, _ ->
        val local = note()
        val six =
            List(6) { files.copy(p, local.id, "same.png", "image/png", "photo".byteInputStream()) }
        assertTrue(runCatching { store.create(p, local, six) }.isFailure)
        assertNull(store.dao.row(p, local.id))
        assertTrue(store.dao.operations(p).isEmpty())
        assertTrue(store.dao.files().isEmpty())
    }

    @Test
    fun thirdOfFiveFilesLosesReplyAndIsConfirmedByHashWithoutReupload() =
        scenario { store, files, engine ->
            val entry = note()
            val batch =
                (1..5).map {
                    files.copy(
                        p,
                        entry.id,
                        "same.png",
                        "image/png",
                        "bytes $it".byteInputStream(),
                    )
                }
            var uploads = 0
            val server =
                object : Server() {
                    override suspend fun upload(
                        id: String,
                        etag: String,
                        attachment: String,
                        file: MultipartBody.Part,
                    ): Response<Attachment> {
                        val parent = entries.getValue(id)
                        assertEquals("\"${parent.version}\"", etag)
                        val local = batch.single { it.id == attachment }
                        val ack =
                            Attachment(local.id, local.name, local.mime, local.size, local.sha)
                        entries[id] =
                            parent.copy(
                                version = parent.version + 1,
                                attachments = parent.attachments + ack,
                            )
                        revision++
                        if (++uploads == 3) throw IOException("after commit")
                        return Response.success(ack)
                    }
                }
            store.create(p, entry, batch)
            engine.run(profile, server)
            assertEquals(3, store.dao.files().size)
            assertEquals(3, uploads)
            assertEquals(Phase.RETRY, store.dao.operations(p).first().phase)
            store.resume(profile)
            SyncEngine(store, files).run(profile, server)
            assertEquals(1, server.creates)
            assertEquals(5, uploads)
            assertEquals(
                batch.map { it.sha },
                server.entries.getValue(entry.id).attachments.map { it.sha256 },
            )
            assertTrue(store.dao.operations(p).isEmpty())
            assertTrue(store.dao.files().isEmpty())
            assertTrue(batch.all { runCatching { files.checked(it) }.isFailure })
        }

    @Test
    fun bothSidesRemainAvailableAfterStaleEdit() = scenario { store, _, engine ->
        val local = note("с телефона").copy(version = 2)
        val remote = local.copy(version = 3, note = "из браузера")
        val server = Server()
        server.entries[remote.id] = remote
        store.dao.saveEntry(local.copy(note = "раньше").row(p))
        store.change(p, local, Change.EDIT)
        engine.run(profile, server)
        val op = store.dao.operations(p).single()
        assertEquals(Phase.CONFLICT, op.phase)
        assertEquals(remote, wire.decodeFromString<Entry>(op.remote!!))
        assertEquals(local, store.dao.row(p, local.id)!!.entry())
        val copy = local.copy(id = freshId(), version = 0)
        store.resolve(profile, op, remote, copy)
        assertEquals(remote, store.dao.row(p, local.id)?.entry())
        assertEquals(copy.id, store.dao.operations(p).single().target)
        engine.run(profile, server)
        assertEquals(2, server.entries.size)
        assertEquals(remote, server.entries[local.id])
        assertEquals(local.note, server.entries[copy.id]?.note)
    }
}
