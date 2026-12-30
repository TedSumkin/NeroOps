package ru.neroops.data.sync

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import ru.neroops.data.local.*
import ru.neroops.data.remote.*

class SyncEngine(private val store: Store, private val files: PrivateFiles) {
    private val dao = store.dao

    companion object {
        // All workers run in the app process. Room session checks also guard the
        // interval between the last network request and a profile switch.
        private val lock = Mutex()
    }

    suspend fun run(profile: Profile, api: DiaryApi) = lock.withLock {
        val initial = store.current(profile)
        if (
            initial.halted ||
                maxOf(initial.retryAt, initial.blockedUntil) > System.currentTimeMillis()
        )
            return@withLock
        try {
            val bootstrap = api.bootstrap().checkedBody().checked()
            val key = profileKey(profile.address, profile.login, bootstrap.pet.id)
            if (profile.id != key)
                throw ApiProblem(
                    Action.HALT,
                    "На сервере другой питомец. Войдите заново для выбора дневника.",
                    401,
                )
            store.setCapabilities(profile, bootstrap)
            if (bootstrap.writable && !flush(profile, api)) return@withLock
            readSnapshot(profile, api, bootstrap.writable)
        } catch (error: Exception) {
            stop(profile, failure(error))
        }
    }

    private suspend fun stop(profile: Profile, issue: ApiProblem) {
        store.update(profile) { current ->
            val attempts = current.attempts + 1
            val now = System.currentTimeMillis()
            val delay =
                if (issue.action == Action.RETRY) retryDelay(attempts, issue.retryAfter, now)
                else null
            val blockedUntil =
                if (
                    issue.code == 429 || (issue.action == Action.RETRY && issue.retryAfter != null)
                ) {
                    now + requireNotNull(retryDelay(minOf(attempts, 4), issue.retryAfter, now))
                } else 0L
            current.copy(
                active = current.active && (issue.code != 401 || current.emailExpiry() == null),
                secret = if (issue.code == 401) null else current.secret,
                writable = current.writable && issue.message != UPDATE_REQUIRED,
                halted = delay == null,
                message = issue.message,
                attempts = attempts,
                retryAt = if (delay == null) 0 else now + delay,
                blockedUntil = blockedUntil,
            )
        }
    }

    private suspend fun remoteCopy(op: Operation, api: DiaryApi, problem: ApiProblem): String? {
        if (problem.remote != null) return problem.remote
        if (problem.code == 404 || problem.code == 410) return null
        return try {
            if (op.kind == Change.PET)
                wire.encodeToString(api.bootstrap().checkedBody().checked().pet)
            else api.find(op.target)?.let { wire.encodeToString(it) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }
    }

    private suspend fun flush(profile: Profile, api: DiaryApi): Boolean {
        val p = profile.id
        while (true) {
            currentCoroutineContext().ensureActive()
            val now = System.currentTimeMillis()
            val op = dao.operations(p).firstOrNull { it.ready(now) } ?: return true
            val sending = store.begin(profile, op)
            val local = if (op.kind == Change.UPLOAD) dao.file(p, checkNotNull(op.fileId)) else null
            try {
                val receipt = deliver(api, op, local?.let { Upload(it) { files.verifiedBytes(it) } })
                store.confirm(profile, sending, receipt.entry, receipt.pet)
                local?.let(files::delete)
            } catch (error: Exception) {
                val issue = failure(error)
                val delay =
                    retryDelay(sending.attempts, issue.retryAfter, System.currentTimeMillis())
                val state =
                    when (issue.action) {
                        Action.CONFLICT -> Phase.CONFLICT
                        Action.CORRECT -> Phase.INVALID
                        Action.HALT -> Phase.PENDING
                        Action.RETRY -> if (delay == null) Phase.MANUAL else Phase.RETRY
                    }
                val remote = if (state == Phase.CONFLICT) remoteCopy(op, api, issue) else null
                store.failed(
                    profile,
                    sending.copy(
                        phase = state,
                        remote = remote,
                        message = issue.message,
                        retryAt =
                            if (state == Phase.RETRY) System.currentTimeMillis() + (delay ?: 0L)
                            else 0,
                        uncertain =
                            op.uncertain ||
                                issue.action == Action.RETRY ||
                                issue.action == Action.HALT,
                    ),
                )
                if (
                    issue.action == Action.HALT ||
                        issue.code == 429 ||
                        (issue.action == Action.RETRY && issue.retryAfter != null) ||
                        error is IOException
                ) {
                    stop(profile, issue)
                    return false
                }
                // Bad input or a conflict only blocks that object's dependants.
            }
        }
    }

    suspend fun history(profile: Profile, api: DiaryApi) = lock.withLock {
        readSnapshot(profile, api, profile.writable)
    }

    private suspend fun readSnapshot(profile: Profile, api: DiaryApi, strict: Boolean) {
        try {
            repeat(2) {
                store.current(profile)
                dao.clearStage(profile.id)
                if (stageOnce(profile, api, strict)) return
            }
            throw ApiProblem(
                Action.RETRY,
                "История менялась во время загрузки. Сохранена предыдущая копия.",
            )
        } finally {
            withContext(NonCancellable) { dao.clearStage(profile.id) }
        }
    }

    private suspend fun stageOnce(profile: Profile, api: DiaryApi, strict: Boolean): Boolean {
        val p = profile.id
        var offset = 0
        var revision: Long? = null
        var total = -1
        do {
            val page = api.page(offset = offset).checkedBody()
            store.current(profile)
            if (offset == 0) {
                revision = page.revision
                total = page.total
            }
            if (strict && (revision == null || page.items.any { it.version <= 0 })) {
                throw ApiProblem(Action.HALT, UPDATE_REQUIRED)
            }
            if (
                page.offset != offset ||
                    page.revision != revision ||
                    page.total != total ||
                    total < 0 ||
                    page.items.size > 200 ||
                    offset + page.items.size > total ||
                    (page.items.isEmpty() && offset < total)
            )
                return false
            val rows =
                page.items.map { entry ->
                    val row = entry.checked(profile.petId).row(p)
                    Staged(row.profile, row.id, row.instant, row.body)
                }
            try {
                dao.stage(rows)
            } catch (_: android.database.sqlite.SQLiteConstraintException) {
                return false
            }
            offset += rows.size
        } while (offset < total)
        val response =
            try {
                api.ids()
            } catch (_: SerializationException) {
                throw ApiProblem(Action.HALT, UPDATE_REQUIRED)
            }
        if (response.code() == 404) {
            response.errorBody()?.close()
            throw ApiProblem(Action.HALT, UPDATE_REQUIRED)
        }
        val ids = response.checkedBody()
        if (response.headers()["X-Diary-Revision"]?.toLongOrNull() != revision) return false
        val staged = dao.stagedIds(p)
        if (ids.size != total || staged.size != total || staged.toSet() != ids.toSet()) return false
        store.publish(profile, revision)
        return true
    }
}
