package ru.neroops.data.local

import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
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

private const val NONCE = 12
private const val OVERHEAD = NONCE + 16
private const val INVALID_FILE = "Локальный файл изменился или недоступен. Выберите его снова."

class PrivateFiles(private val root: File, private val key: SecretKey) {
    private fun cipher(mode: Int, nonce: ByteArray, profile: String, id: String, parent: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD("pending-v1/$profile/$id/$parent".encodeToByteArray())
        }

    private fun encrypt(source: InputStream, temp: File, profile: String, id: String, parent: String) =
        FileOutputStream(temp).use { out ->
            val nonce = ByteArray(NONCE).also(SecureRandom()::nextBytes)
            val aes = cipher(Cipher.ENCRYPT_MODE, nonce, profile, id, parent)
            out.write(nonce)
            val sink = object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    aes.update(b, off, len)?.let { out.write(it) }
                }
            }
            val digest = source.digestTo(sink, MAX_BYTES)
            out.write(aes.doFinal())
            out.fd.sync()
            digest
        }

    private fun read(file: PendingFile, source: File): ByteArray {
        require(file.size in 1..MAX_BYTES && source.length() == file.size + OVERHEAD) { INVALID_FILE }
        val encrypted = source.readBytes()
        val aes = cipher(Cipher.DECRYPT_MODE, encrypted.copyOf(NONCE), file.profile, file.id, file.parent)
        val bytes = try {
            aes.doFinal(encrypted, NONCE, encrypted.size - NONCE)
        } catch (e: java.security.GeneralSecurityException) {
            throw IllegalArgumentException(INVALID_FILE, e)
        }
        require(bytes.size.toLong() == file.size &&
            MessageDigest.getInstance("SHA-256").digest(bytes).hex() == file.sha) { INVALID_FILE }
        return bytes
    }

    /** Only during an authenticated upgrade. Verify before atomically replacing the source. */
    fun migrate(pending: List<PendingFile>) {
        for (file in pending) {
            val source = path(file.profile, file.id)
            if (!source.exists()) continue // Leave the existing missing-file recovery UI available.
            if (source.length() != file.size) {
                read(file, source)
                continue
            }
            val temp = File(source.path + ".part")
            try {
                val digest = source.inputStream().use {
                    encrypt(it, temp, file.profile, file.id, file.parent)
                }
                require(digest == (file.size to file.sha)) { INVALID_FILE }
                read(file, temp)
                Files.move(temp.toPath(), source.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        }
    }

    fun verifiedBytes(file: PendingFile): ByteArray = read(file, path(file.profile, file.id))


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
            val (size, sha) = encrypt(source, temp, p, id, parent)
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
        read(file, path)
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
