package ru.neroops

import java.io.ByteArrayInputStream
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.local.*
import ru.neroops.data.remote.profileKey

class PrivateFilesTest {
    @Test
    fun streamsTheActualBytesAndCleansInterruptedCopiesAndOrphans() {
        val root = Files.createTempDirectory("nero-files").toFile()
        val vault = PrivateFiles(root)
        val p = profileKey("https://host:8443", "dog", freshId())
        val parent = freshId()
        try {
            fun save(n: Int, name: String = "имя.png", mime: String = "image/png") =
                vault.copy(p, parent, name, mime, ByteArrayInputStream(ByteArray(n)))
            val first = save(12 * 1024 * 1024)
            val second = save(8)
            assertNotEquals(first.id, second.id)
            assertEquals(12L * 1024 * 1024, vault.checked(first).length())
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
