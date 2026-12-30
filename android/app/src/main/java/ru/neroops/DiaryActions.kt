package ru.neroops

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.*
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.SyncWork
import ru.neroops.data.sync.find

abstract class DiaryActions(application: Application) : AndroidViewModel(application) {
    protected val app = application as NeroApp
    protected val store = app.store
    protected val dao = store.dao

    suspend fun cachedReport(p: Profile, key: String): CachedReport? =
        withContext(Dispatchers.IO) {
            store.current(p)
            dao.report(p.id, key)
        }

    suspend fun cacheReport(p: Profile, report: CachedReport) =
        withContext(Dispatchers.IO) {
            store.current(p)
            require(report.profile == p.id)
            dao.saveReport(report)
        }

    // The callback belongs to this exact authenticated client, including requests
    // made after bootstrap (reports, files, account management, etc.).
    protected fun interactiveService(p: Profile): DiaryApi = p.openService {
        viewModelScope.launch(Dispatchers.IO) { store.rejectEmailSession(p) }
    }

    suspend fun session(p: Profile): DiaryApi =
        withContext(Dispatchers.IO) {
            val current = store.current(p)
            if (app.serverOrigin != current.address)
                throw ApiProblem(Action.HALT, "Профиль относится к другому дневнику.")
            if (current.blockedUntil > System.currentTimeMillis())
                throw ApiProblem(Action.RETRY, RATE_LIMITED, 429)
            val api =
                try {
                    interactiveService(current)
                } catch (_: Exception) {
                    store.update(p) {
                        it.copy(
                            active = current.emailExpiry() == null,
                            halted = true,
                            secret = null,
                            message = LOGIN_REQUIRED,
                        )
                    }
                    throw ApiProblem(Action.HALT, LOGIN_REQUIRED)
                }
            val remote = api.bootstrap().checkedBody().checked()
            if (remote.pet.id != p.petId) throw ApiProblem(Action.HALT, LOGIN_REQUIRED)
            store.current(p)
            api
        }

    private suspend fun mutate(p: Profile, action: suspend () -> Unit) =
        withContext(Dispatchers.IO) {
            store.current(p)
            action()
            SyncWork.enqueue(app, p.id)
        }

    suspend fun retry(p: Profile, target: String? = null) = mutate(p) { store.resume(p, target) }

    suspend fun startWalk(p: Profile) = store.startWalk(p, System.currentTimeMillis())

    suspend fun stopWalk(p: Profile, draft: WalkDraft) =
        store.stopWalk(p, draft, System.currentTimeMillis())

    suspend fun discardWalk(p: Profile, draft: WalkDraft) = store.discardWalk(p, draft)

    suspend fun saveWalk(p: Profile, draft: WalkDraft, minutes: Int) =
        mutate(p) { store.saveWalk(p, draft, minutes) }

    suspend fun save(p: Profile, entry: Entry, files: List<PendingFile>, rejected: Operation?) =
        mutate(p) {
            files.forEach { app.files.checked(it) }
            when {
                rejected != null -> store.correct(p, rejected, entry)
                entry.version == 0L -> store.create(p.id, entry, files)
                else -> store.change(p.id, entry, Change.EDIT, files)
            }
        }

    suspend fun savePet(p: Profile, pet: Pet, op: Operation?) =
        mutate(p) {
            if (op == null) store.changePet(p.id, pet)
            else {
                val base =
                    op.remote?.let { wire.decodeFromString<Pet>(it) }
                        ?: session(p).bootstrap().checkedBody().pet
                require(base.version == pet.version) { "Профиль изменился. Сверьте его ещё раз." }
                store.resolvePet(p, op, base, pet)
            }
        }

    suspend fun acceptPet(p: Profile, op: Operation) =
        mutate(p) {
            store.resolvePet(p, op, session(p).bootstrap().checkedBody().pet, null)
        }

    suspend fun remove(p: Profile, entry: Entry, fileId: String? = null) =
        mutate(p) {
            store.change(
                p.id,
                entry,
                if (fileId == null) Change.DELETE else Change.DELETE_FILE,
                fileId = fileId,
            )
        }

    suspend fun pick(p: Profile, parent: String, uris: List<Uri>, count: Int): List<PendingFile> =
        withContext(Dispatchers.IO) {
            app.ready.await()
            store.current(p)
            require(uris.size + count <= 5) { "К записи можно приложить до пяти файлов" }
            val copied = mutableListOf<PendingFile>()
            try {
                val resolver = app.contentResolver
                for (uri in uris) {
                    require(uri.scheme == "content") { "Выберите файл через системное меню" }
                    val name =
                        resolver
                            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { if (it.moveToFirst()) it.getString(0) else null }
                            ?: "attachment"
                    val mime = resolver.getType(uri).orEmpty().lowercase()
                    val source =
                        resolver.openInputStream(uri)
                            ?: throw IllegalArgumentException("Файл недоступен")
                    copied += app.files.copy(p.id, parent, name, mime, source)
                }
                copied
            } catch (e: Exception) {
                copied.forEach(app.files::delete)
                throw e
            }
        }

    fun discardDraft(files: List<PendingFile>) {
        viewModelScope.launch(Dispatchers.IO) {
            files.forEach { if (dao.file(it.profile, it.id) == null) app.files.delete(it) }
        }
    }

    suspend fun attach(p: Profile, entry: Entry, uris: List<Uri>, invalid: Operation? = null) =
        mutate(p) {
            if (invalid != null) require(uris.size == 1) { "Выберите один файл для замены" }
            val added = pick(p, entry.id, uris, if (invalid == null) entry.attachments.size else 0)
            try {
                if (invalid == null) store.change(p.id, entry, Change.UPLOAD, added)
                else store.fixFile(p, invalid, added.single())?.let(app.files::delete)
            } catch (e: Exception) {
                discardDraft(added)
                throw e
            }
        }

    suspend fun decide(p: Profile, op: Operation, makeCopy: Boolean) =
        mutate(p) {
            val local = checkNotNull(dao.row(p.id, op.target)).entry()
            val remote =
                if (op.kind == Change.CREATE && op.phase == Phase.INVALID && !op.uncertain) null
                else session(p).find(op.target)
            val copy =
                if (makeCopy) local.copy(id = freshId(), version = 0, attachments = emptyList())
                else null
            val added = mutableListOf<PendingFile>()
            try {
                if (copy != null) {
                    for (file in dao.pendingFiles(p.id, op.target)) {
                        added +=
                            app.files.copy(
                                p.id,
                                copy.id,
                                file.name,
                                file.mime,
                                app.files.verifiedBytes(file).inputStream(),
                            )
                    }
                }
                store.resolve(p, op, remote, copy, added).forEach(app.files::delete)
            } catch (e: Exception) {
                discardDraft(added)
                throw e
            }
        }

    suspend fun viewFile(p: Profile, file: Attachment): Intent =
        withContext(Dispatchers.IO) {
            require(file.mime_type in acceptedTypes && file.size_bytes in 0..MAX_BYTES)
            val dir = File(app.cacheDir, "open").apply { mkdirs() }
            val extension = when (file.mime_type) {
                "application/pdf" -> "pdf"
                "image/jpeg" -> "jpg"
                else -> file.mime_type.substringAfter('/')
            }
            val output = File(dir, "${freshId()}.$extension")
            try {
                val digest =
                    session(p).file(requireUuid(file.id)).checkedBody().use { response ->
                        TemporaryFiles.output(output).use {
                            response.byteStream().digestTo(it, file.size_bytes)
                        }
                    }
                require(
                    digest.first == file.size_bytes && digest.second.equals(file.sha256, true)
                ) {
                    "Файл не совпал с контрольной суммой"
                }
                store.current(p)
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", output)
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, file.mime_type)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
                output.delete()
                throw e
            }
        }
}
