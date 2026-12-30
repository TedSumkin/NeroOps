package ru.neroops.data.local

import androidx.room.withTransaction
import java.util.concurrent.CancellationException
import ru.neroops.data.remote.*

class StaleSession : CancellationException("Profile changed")

/** Each user action and each acknowledgement is a separate short transaction. */
class Store(val db: DiaryDb) {
    val dao = db.dao()

    suspend fun current(profile: Profile): Profile =
        dao.active()?.takeIf {
            it.id == profile.id && it.session == profile.session
        } ?: throw StaleSession()

    // The server may reject a request made before a newer login for the same diary.
    suspend fun rejectEmailSession(profile: Profile) = db.withTransaction {
        val active = dao.active() ?: return@withTransaction
        if (
            active.id != profile.id ||
                active.session != profile.session ||
                active.emailExpiry() == null
        )
            return@withTransaction
        dao.saveProfile(
            active.copy(
                active = false,
                halted = true,
                secret = null,
                session = freshId(),
                message = LOGIN_REQUIRED,
            )
        )
    }

    private suspend fun writable(id: String): Profile {
        val active = dao.active()?.takeIf { it.id == id } ?: throw StaleSession()
        require(active.writable) { UPDATE_REQUIRED }
        return active
    }

    suspend fun activate(profile: Profile, bootstrap: Bootstrap) = db.withTransaction {
        val old = dao.profile(profile.id)
        dao.pauseAll()
        val pet =
            if (old != null && dao.pending(profile.id, PET_TARGET)) old.petJson else profile.petJson
        val blocked = old?.blockedUntil?.takeIf { it > System.currentTimeMillis() } ?: 0L
        dao.saveProfile(
            profile.copy(
                petJson = pet,
                lastFull = old?.lastFull,
                revision = old?.revision,
                retryAt = blocked,
                blockedUntil = blocked,
                message = if (blocked > 0) RATE_LIMITED else profile.message,
            )
        )
        if (old?.lastFull == null) {
            for (entry in bootstrap.recent_entries) {
                if (!dao.pending(profile.id, entry.id))
                    dao.saveEntry(entry.checked(profile.petId).row(profile.id))
            }
        }
    }

    suspend fun update(profile: Profile, transform: (Profile) -> Profile) = db.withTransaction {
        dao.saveProfile(transform(current(profile)))
    }

    suspend fun setCapabilities(profile: Profile, bootstrap: Bootstrap) = db.withTransaction {
        val p = current(profile)
        val comparison =
            dao.operations(p.id).firstOrNull {
                it.kind == Change.PET &&
                    it.phase in setOf(Phase.CONFLICT, Phase.INVALID) &&
                    it.remote == null
            }
        if (comparison != null && bootstrap.pet.version > 0)
            dao.saveOp(comparison.copy(remote = wire.encodeToString(bootstrap.pet)))
        val pet =
            if (dao.pending(p.id, PET_TARGET)) p.petJson else wire.encodeToString(bootstrap.pet)
        dao.saveProfile(
            p.copy(
                petJson = pet,
                zone = bootstrap.timezone,
                writable = bootstrap.writable,
                catalog = wire.encodeToString(bootstrap.entry_types),
                message = if (bootstrap.writable) null else UPDATE_REQUIRED,
            )
        )
    }

    suspend fun publish(profile: Profile, revision: Long?) = db.withTransaction {
        val current = current(profile)
        dao.merge(profile.id)
        dao.prune(profile.id)
        dao.clearStage(profile.id)
        dao.saveProfile(
            current.copy(
                lastFull = System.currentTimeMillis(),
                revision = revision,
                attempts = 0,
                retryAt = 0,
                message = if (current.writable) null else UPDATE_REQUIRED,
            )
        )
    }

    private suspend fun requireFree(p: String, target: String) {
        require(!dao.pending(p, target)) { "Дождитесь отправки предыдущего изменения" }
    }

    private suspend fun addFiles(
        p: String,
        entry: Entry,
        files: List<PendingFile>,
        dependency: String?,
        prepareFirst: (Operation) -> Operation = { it },
    ) {
        require(files.size + entry.attachments.size <= 5) {
            "К записи можно приложить до пяти файлов"
        }
        var previous = dependency
        files.forEach { file ->
            require(file.parent == entry.id && file.profile == p)
            dao.insertFile(file)
            val op =
                Operation(
                    p,
                    entry.id,
                    Change.UPLOAD,
                    "",
                    fileId = file.id,
                    afterId = previous,
                    baseVersion = if (previous == null) entry.version else 0,
                )
            dao.saveOp(if (previous == null) prepareFirst(op) else op)
            previous = op.id
        }
    }

    private suspend fun checkWalk(p: Profile, expected: WalkDraft?) {
        require(current(p).writable) { UPDATE_REQUIRED }
        require(dao.walk(p.id) == expected) { "Прогулка уже изменилась" }
    }

    suspend fun startWalk(p: Profile, now: Long) = db.withTransaction {
        checkWalk(p, null)
        dao.saveWalk(WalkDraft(p.id, freshId(), now))
    }

    suspend fun stopWalk(p: Profile, draft: WalkDraft, now: Long) = db.withTransaction {
        checkWalk(p, draft)
        dao.saveWalk(draft.stop(now))
    }

    suspend fun discardWalk(p: Profile, draft: WalkDraft) = db.withTransaction {
        checkWalk(p, draft)
        dao.removeWalk(draft)
    }

    suspend fun saveWalk(p: Profile, draft: WalkDraft, minutes: Int) = db.withTransaction {
        checkWalk(p, draft)
        create(p.id, draft.entry(p.petId, minutes))
        dao.removeWalk(draft)
    }

    suspend fun create(p: String, entry: Entry, files: List<PendingFile> = emptyList()) =
        db.withTransaction {
            entry.checked(writable(p).petId)
            require(entry.version == 0L && entry.attachments.isEmpty())
            requireFree(p, entry.id)
            dao.insertEntry(entry.row(p))
            val op = Operation(p, entry.id, Change.CREATE, wire.encodeToString(entry))
            dao.saveOp(op)
            addFiles(p, entry, files, op.id)
        }

    suspend fun change(
        p: String,
        entry: Entry,
        kind: Change,
        files: List<PendingFile> = emptyList(),
        fileId: String? = null,
    ) = db.withTransaction {
        entry.checked(writable(p).petId)
        requireFree(p, entry.id)
        val original = dao.row(p, entry.id)?.entry()
        require(entry.version > 0 && (original == null || original.type == entry.type))
        require(kind in setOf(Change.EDIT, Change.DELETE, Change.DELETE_FILE, Change.UPLOAD))
        // A complete refresh may have seen a newer version (or a deletion)
        // while the editor or Android file picker was open. Never discard the
        // user's draft or send it against a version the user hasn't reviewed.
        val stale = original?.version != entry.version
        fun prepare(op: Operation) =
            if (!stale) op
            else
                op.copy(
                    phase = Phase.CONFLICT,
                    remote = original?.let { wire.encodeToString(it) },
                    message =
                        if (original == null) "Запись удалена на другом устройстве."
                        else "Запись изменилась, пока была открыта. Сверьте оба варианта.",
                )
        if (stale || kind == Change.EDIT) dao.saveEntry(entry.row(p))
        if (kind == Change.UPLOAD) {
            require(files.isNotEmpty())
            addFiles(p, entry, files, null, ::prepare)
        } else {
            if (kind == Change.DELETE_FILE) require(entry.attachments.any { it.id == fileId })
            if (kind != Change.EDIT) require(files.isEmpty())
            val op =
                Operation(
                    p,
                    entry.id,
                    kind,
                    wire.encodeToString(entry),
                    fileId = fileId,
                    baseVersion = entry.version,
                )
            dao.saveOp(prepare(op))
            addFiles(p, entry, files, op.id)
        }
    }

    suspend fun changePet(p: String, pet: Pet) = db.withTransaction {
        val current = writable(p)
        requireFree(p, PET_TARGET)
        require(pet.id == current.petId && pet.version > 0)
        val body = wire.encodeToString(pet)
        dao.saveProfile(current.copy(petJson = body))
        val op = Operation(p, PET_TARGET, Change.PET, body, baseVersion = pet.version)
        dao.saveOp(
            if (pet.version == current.pet().version) op
            else
                op.copy(
                    phase = Phase.CONFLICT,
                    remote = current.petJson,
                    message = "Профиль изменился, пока была открыта форма. Сверьте поля.",
                )
        )
    }

    suspend fun begin(profile: Profile, op: Operation): Operation = db.withTransaction {
        require(current(profile).writable)
        if (dao.operation(profile.id, op.id) != op) throw StaleSession()
        val sending =
            op.copy(
                phase = Phase.SENDING,
                attempts = op.attempts + 1,
                uncertain = true,
                retryAt = 0,
                message = null,
            )
        dao.saveOp(sending)
        sending
    }

    suspend fun failed(profile: Profile, op: Operation) = db.withTransaction {
        current(profile)
        if (dao.operation(profile.id, op.id) != null) dao.saveOp(op)
    }

    suspend fun confirm(profile: Profile, op: Operation, entry: Entry?, pet: Pet? = null) =
        db.withTransaction {
            val current = current(profile)
            if (dao.operation(profile.id, op.id) != op) throw StaleSession()
            when (op.kind) {
                Change.PET -> {
                    require(pet != null && pet.id == profile.petId)
                    dao.saveProfile(current.copy(petJson = wire.encodeToString(pet)))
                }
                Change.DELETE -> dao.removeEntry(profile.id, op.target)
                else -> {
                    require(entry != null && entry.id == op.target)
                    dao.saveEntry(entry.checked(current.petId).row(profile.id))
                    dao.advance(profile.id, op.id, entry.version)
                    if (op.kind == Change.UPLOAD)
                        dao.removeFile(profile.id, checkNotNull(op.fileId))
                }
            }
            dao.removeOp(profile.id, op.id)
        }

    suspend fun resume(profile: Profile, target: String? = null) = db.withTransaction {
        val p = current(profile)
        if (p.secret == null) throw ApiProblem(Action.HALT, LOGIN_REQUIRED)
        if (p.blockedUntil > System.currentTimeMillis()) {
            dao.saveProfile(
                p.copy(halted = false, message = RATE_LIMITED, retryAt = p.blockedUntil)
            )
            return@withTransaction
        }
        for (op in dao.operations(p.id)) {
            if (
                (target == null || target == op.target) &&
                    op.phase in setOf(Phase.MANUAL, Phase.RETRY)
            ) {
                dao.saveOp(
                    op.copy(phase = Phase.PENDING, attempts = 0, retryAt = 0, message = null)
                )
            }
        }
        dao.saveProfile(p.copy(halted = false, message = null, attempts = 0, retryAt = 0))
    }

    private suspend fun verifyDecision(profile: Profile, op: Operation) {
        current(profile)
        require(
            op.profile == profile.id &&
                dao.operation(profile.id, op.id) == op &&
                op.phase in setOf(Phase.INVALID, Phase.CONFLICT)
        ) {
            "Состояние записи изменилось"
        }
    }

    // A rejected request is immutable. Replace it with a fresh operation and
    // reconnect its children instead of altering the original replay payload.
    private suspend fun replace(old: Operation, replacement: Operation) {
        dao.removeOp(old.profile, old.id)
        dao.saveOp(replacement)
        dao.operations(old.profile)
            .filter { it.afterId == old.id }
            .forEach {
                dao.saveOp(it.copy(afterId = replacement.id))
            }
    }

    suspend fun correct(profile: Profile, op: Operation, entry: Entry) = db.withTransaction {
        verifyDecision(profile, op)
        entry.checked(writable(profile.id).petId)
        require(
            op.target == entry.id &&
                op.phase == Phase.INVALID &&
                op.kind in setOf(Change.CREATE, Change.EDIT)
        )
        dao.saveEntry(entry.row(profile.id))
        replace(
            op,
            Operation(
                profile.id,
                entry.id,
                op.kind,
                wire.encodeToString(entry),
                baseVersion = op.baseVersion,
            ),
        )
    }

    suspend fun fixFile(profile: Profile, op: Operation, newFile: PendingFile) =
        db.withTransaction {
            verifyDecision(profile, op)
            writable(profile.id)
            require(
                op.kind == Change.UPLOAD &&
                    op.phase == Phase.INVALID &&
                    newFile.parent == op.target &&
                    newFile.profile == profile.id
            )
            val old = dao.file(profile.id, checkNotNull(op.fileId))
            dao.removeFile(profile.id, op.fileId)
            dao.insertFile(newFile)
            replace(
                op,
                Operation(
                    profile.id,
                    op.target,
                    Change.UPLOAD,
                    "",
                    fileId = newFile.id,
                    baseVersion = op.baseVersion,
                ),
            )
            old
        }

    suspend fun resolve(
        profile: Profile,
        op: Operation,
        server: Entry?,
        copy: Entry? = null,
        copiedFiles: List<PendingFile> = emptyList(),
    ): List<PendingFile> = db.withTransaction {
        verifyDecision(profile, op)
        val p = profile.id
        require(op.target != PET_TARGET && (server == null || server.id == op.target))
        val abandoned = dao.pendingFiles(p, op.target)
        dao.removeGroup(p, op.target)
        abandoned.forEach { dao.removeFile(p, it.id) }
        if (server == null) dao.removeEntry(p, op.target)
        else dao.saveEntry(server.checked(profile.petId).row(p))
        if (copy != null) {
            require(copy.id != op.target && copiedFiles.size == abandoned.size)
            create(p, copy, copiedFiles)
        }
        abandoned
    }

    suspend fun resolvePet(profile: Profile, op: Operation, server: Pet, merged: Pet?) =
        db.withTransaction {
            verifyDecision(profile, op)
            require(op.kind == Change.PET && server.id == profile.petId)
            dao.removeOp(profile.id, op.id)
            dao.saveProfile(current(profile).copy(petJson = wire.encodeToString(server)))
            if (merged != null) changePet(profile.id, merged)
        }
}
