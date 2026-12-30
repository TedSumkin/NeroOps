package ru.neroops

import java.io.ByteArrayInputStream
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.local.*
import ru.neroops.data.remote.profileKey

class PrivateFilesTest {
    @Test
    fun queuedAttachmentsAreNeverWrittenAsPlaintextOrInterchangeable() {
        val root = Files.createTempDirectory("nero-sealed").toFile()
        val vault = PrivateFiles(root, javax.crypto.KeyGenerator.getInstance("AES").generateKey())
        val p = profileKey("https://host:8443", "dog", freshId())
        val parent = freshId()
        try {
            val bytes = "%PDF-1.7 private test".encodeToByteArray()
            fun add() = vault.copy(p, parent, "one.pdf", "application/pdf", bytes.inputStream())
            val a = add()
            val b = add()
            val raw = root.resolve(p).resolve(a.id)
            val other = root.resolve(p).resolve(b.id)
            assertFalse(bytes.contentEquals(raw.readBytes()))
            assertFalse(raw.readBytes().contentEquals(other.readBytes()))
            raw.writeBytes(other.readBytes())
            assertThrows(Exception::class.java) { vault.checked(a) }
            assertTrue(raw.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun interruptedUpgradeResumesWithoutReplacingDamagedOrAlreadyEncryptedFiles() {
        val root = Files.createTempDirectory("nero-upgrade").toFile()
        fun vault() = PrivateFiles(root, javax.crypto.KeyGenerator.getInstance("AES").generateKey())
        val files = vault()
        val p = profileKey("https://host:8443", "dog", freshId())
        val parent = freshId()
        try {
            val bytes = "legacy document".encodeToByteArray()
            fun add() = files.copy(p, parent, "one.pdf", "application/pdf", bytes.inputStream())
            val first = add()
            val second = add()
            val path = files.checked(first)
            val broken = files.checked(second)
            path.writeBytes(bytes)
            broken.writeBytes(ByteArray(bytes.size))
            assertThrows(Exception::class.java) { files.checked(first) }
            assertThrows(Exception::class.java) { files.migrate(listOf(first, second)) }
            val encrypted = path.readBytes()
            assertFalse(encrypted.contentEquals(bytes))
            assertArrayEquals(ByteArray(bytes.size), broken.readBytes())
            broken.writeBytes(bytes)
            files.migrate(listOf(first, second))
            assertArrayEquals(bytes, files.verifiedBytes(second))
            assertArrayEquals(encrypted, path.readBytes())
            assertThrows(Exception::class.java) { vault().migrate(listOf(first)) }
            assertArrayEquals(encrypted, path.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun streamsTheActualBytesAndCleansInterruptedCopiesAndOrphans() {
        val root = Files.createTempDirectory("nero-files").toFile()
        val vault = PrivateFiles(root, javax.crypto.KeyGenerator.getInstance("AES").generateKey())
        val p = profileKey("https://host:8443", "dog", freshId())
        val parent = freshId()
        try {
            fun save(n: Int, name: String = "имя.png", mime: String = "image/png") =
                vault.copy(p, parent, name, mime, ByteArrayInputStream(ByteArray(n)))
            val first = save(12 * 1024 * 1024)
            val second = save(8)
            assertNotEquals(first.id, second.id)
            assertEquals(12L * 1024 * 1024, vault.verifiedBytes(first).size.toLong())
            assertThrows(IllegalArgumentException::class.java) { save(12 * 1024 * 1024 + 1) }
            assertThrows(IllegalArgumentException::class.java) { save(1, "no.gif", "image/gif") }
            assertThrows(IllegalArgumentException::class.java) { save(0) }
            assertEquals(2, root.walk().filter { it.isFile }.count())
            vault.checked(second).writeText("wrong")
            assertThrows(Exception::class.java) { vault.checked(second) }
            vault.cleanup(listOf(first))
            assertEquals(1, root.walk().filter { it.isFile }.count())
            vault.delete(first)
            assertThrows(Exception::class.java) { vault.checked(first) }
            assertThrows(IllegalArgumentException::class.java) {
                vault.checked(first.copy(id = "../../outside"))
            }
        } finally {
            root.deleteRecursively()
        }
        Unit
    }
}
