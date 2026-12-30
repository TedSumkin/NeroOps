package ru.neroops.data.sync

import java.io.File
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.feature.sameContent

data class Confirmation(val entry: Entry? = null, val pet: Pet? = null)

data class Upload(val metadata: PendingFile, val source: () -> File)

private fun conflict(entry: Entry? = null): Nothing {
    throw ApiProblem(
        Action.CONFLICT,
        "Варианты не совпадают. Сверьте запись с сервером.",
        remote = entry?.let { wire.encodeToString(it) },
    )
}

private fun tag(version: Long): String {
    if (version <= 0) throw ApiProblem(Action.CONFLICT, "Нет версии. Обновите историю.")
    return "\"$version\""
}

suspend fun DiaryApi.find(id: String): Entry? {
    val response = entry(id)
    if (response.code() == 404) {
        response.errorBody()?.close()
        return null
    }
    val item = response.checkedBody()
    if (item.id != id) throw ApiProblem(Action.HALT, BAD_DATA)
    return item
}

private fun checkFile(file: PendingFile, entry: Entry): Boolean {
    if (file.parent != entry.id) conflict(entry)
    val remote = entry.attachments.find { it.id == file.id } ?: return false
    if (
        !file.sha.equals(remote.sha256, true) ||
            remote.size_bytes != file.size ||
            remote.mime_type != file.mime
    )
        conflict(entry)
    return true
}

private suspend fun sendFile(
    api: DiaryApi,
    op: Operation,
    upload: Upload?,
    current: Entry?,
): Confirmation {
    val file = upload?.metadata ?: throw ApiProblem(Action.CORRECT, "Выберите файл заново.")
    if (current != null) {
        if (checkFile(file, current)) return Confirmation(current)
        if (current.version != op.baseVersion) conflict(current)
    }
    val source =
        try {
            upload.source()
        } catch (_: IOException) {
            throw ApiProblem(Action.CORRECT, "Файл не открывается. Выберите его заново.")
        } catch (_: IllegalArgumentException) {
            throw ApiProblem(Action.CORRECT, "Файл повреждён или отсутствует. Выберите его заново.")
        }
    val part =
        MultipartBody.Part.createFormData(
            "file",
            file.name,
            source.asRequestBody(file.mime.toMediaType()),
        )
    val receipt = api.upload(op.target, tag(op.baseVersion), file.id, part).checkedBody()
    if (receipt.id != file.id || !receipt.sha256.equals(file.sha, true)) conflict()
    val updated = api.entry(op.target).checkedBody()
    if (!checkFile(file, updated) || updated.version <= op.baseVersion) conflict(updated)
    return Confirmation(updated)
}

private suspend fun sendPet(api: DiaryApi, op: Operation): Confirmation {
    val expected = wire.decodeFromString<Pet>(op.body)
    fun validate(pet: Pet) {
        if (pet.id != expected.id || pet.changes() != expected.changes()) {
            throw ApiProblem(
                Action.CONFLICT,
                "Профиль изменился. Сверьте поля.",
                remote = wire.encodeToString(pet),
            )
        }
    }
    if (op.uncertain) {
        val remote = api.bootstrap().checkedBody().checked().pet
        if (remote.version != op.baseVersion || remote.changes() == expected.changes()) {
            validate(remote)
            return Confirmation(pet = remote)
        }
    }
    val saved = api.editPet(tag(op.baseVersion), expected.changes()).checkedBody()
    validate(saved)
    return Confirmation(pet = saved)
}

/**
 * The caller has already verified the active pet and strict replay capabilities. Use the
 * pre-attempt state to distinguish a new request from a crashed attempt.
 */
suspend fun deliver(api: DiaryApi, op: Operation, upload: Upload?): Confirmation {
    if (op.kind == Change.PET) return sendPet(api, op)
    val uncertain = op.uncertain || op.phase == Phase.SENDING
    val current = if (uncertain) api.find(op.target) else null
    if (uncertain && current == null && op.kind != Change.CREATE) {
        if (op.kind == Change.DELETE) return Confirmation()
        throw ApiProblem(Action.CONFLICT, "Запись удалена на другом устройстве.", 404)
    }
    return when (op.kind) {
        Change.CREATE,
        Change.EDIT -> {
            val intended = wire.decodeFromString<Entry>(op.body)
            if (current != null) {
                if (sameContent(intended, current)) return Confirmation(current)
                if (op.kind == Change.CREATE || current.version != op.baseVersion) conflict(current)
            }
            val saved =
                if (op.kind == Change.CREATE) api.create(intended.creation()).checkedBody()
                else api.edit(op.target, tag(op.baseVersion), intended.changes()).checkedBody()
            if (!sameContent(intended, saved) || saved.version < 1) conflict(saved)
            Confirmation(saved)
        }
        Change.DELETE -> {
            if (current != null && current.version != op.baseVersion) conflict(current)
            api.remove(op.target, tag(op.baseVersion)).checkStatus()
            Confirmation()
        }
        Change.UPLOAD -> sendFile(api, op, upload, current)
        Change.DELETE_FILE -> {
            val id = requireNotNull(op.fileId)
            if (current != null) {
                if (current.attachments.none { it.id == id }) return Confirmation(current)
                if (current.version != op.baseVersion) conflict(current)
            }
            api.removeFile(id, tag(op.baseVersion)).checkStatus()
            val saved = api.entry(op.target).checkedBody()
            if (saved.attachments.any { it.id == id } || saved.version <= op.baseVersion)
                conflict(saved)
            Confirmation(saved)
        }
        Change.PET -> error("Unreachable")
    }
}
