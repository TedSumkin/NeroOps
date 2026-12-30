package ru.neroops.data.local

import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import ru.neroops.data.remote.hex
import ru.neroops.data.remote.requireUuid

const val MAX_BYTES = 12L * 1024 * 1024
val acceptedTypes = setOf("image/png", "image/jpeg", "image/webp", "image/heic", "application/pdf")

fun InputStream.digestTo(output: OutputStream, max: Long): Pair<Long, String> {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var size = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        size += n
        require(size <= max) { "Файл превышает допустимый размер" }
        hash.update(buffer, 0, n)
        output.write(buffer, 0, n)
    }
    return size to hash.digest().hex()
}

object Discard : OutputStream() {
    override fun write(b: Int) = Unit

    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}

class PrivateFiles(private val root: File) {
    private fun path(profile: String, id: String): File {
        require(Regex("[0-9a-f]{64}").matches(profile))
        return File(File(root, profile), requireUuid(id))
    }

    fun copy(
        p: String,
        parent: String,
        name: String,
        mime: String,
        input: InputStream,
    ): PendingFile = input.use { source ->
        requireUuid(parent)
        require(mime in acceptedTypes) { "Подходят JPEG, PNG, WebP, HEIC и PDF" }
        val id = freshId()
        val final = path(p, id)
        val folder = checkNotNull(final.parentFile)
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot save attachment")
        val temp = File(folder, "$id.part")
        try {
            val (size, sha) =
                FileOutputStream(temp).use { out ->
                    source.digestTo(out, MAX_BYTES).also { out.fd.sync() }
                }
            require(size > 0) { "Выбран пустой файл" }
            val filename =
                name
                    .substringAfterLast('/')
                    .replace(Regex("[\\p{Cntrl}\"\\\\]"), "_")
                    .take(200)
                    .ifBlank { "attachment" }
            Files.move(temp.toPath(), final.toPath(), StandardCopyOption.ATOMIC_MOVE)
            PendingFile(p, id, parent, filename, mime, size, sha)
        } finally {
            temp.delete()
        }
    }

    fun checked(file: PendingFile): File {
        val path = path(file.profile, file.id)
        require(
            path.isFile &&
                path.length() == file.size &&
                path.inputStream().use { it.digestTo(Discard, MAX_BYTES).second } == file.sha
        ) {
            "Локальный файл изменился или недоступен. Выберите его снова."
        }
        return path
    }

    fun delete(file: PendingFile) {
        path(file.profile, file.id).delete()
    }

    /** Run once at process startup, before accepting a file picker result. */
    fun cleanup(pending: List<PendingFile>) {
        val keep = pending.map { path(it.profile, it.id) }.toHashSet()
        root.walkBottomUp().forEach {
            if (it.isFile && it !in keep) it.delete()
            if (it.isDirectory && it != root && it.list()?.isEmpty() == true) it.delete()
        }
    }
}
