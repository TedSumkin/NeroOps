package ru.neroops

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.local.*
import ru.neroops.data.remote.*

class ExportTest {
    private val sample = wire.decodeFromString<Bootstrap>(sampleJson())
    private val digest = MessageDigest.getInstance("SHA-256").digest("1".toByteArray()).hex()
    private val attachment = Attachment(freshId(), "same.png", "image/png", 1, digest)
    private val row =
        sample.recent_entries
            .last()
            .copy(
                note = "Строка, 1\n\"цитата\"",
                attachments = listOf(attachment, attachment.copy(id = freshId())),
            )

    private fun zip(
        file: File,
        last: String? = "1",
        csvId: String = row.id,
        extra: Boolean = false,
        exercises: List<Exercise>? = null,
    ) {
        ZipOutputStream(file.outputStream()).use { out ->
            fun add(name: String, text: String) {
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
            add("pet.json", wire.encodeToString(sample.pet))
            add("entries.json", wire.encodeToString(listOf(row)))
            add(
                "entries.csv",
                "id,type,occurred_at,note,payload\r\n" +
                    "$csvId,note,${row.occurred_at},\"Строка, 1\n\"\"цитата\"\"\",\"{\"\"title\"\":null}\"\r\n",
            )
            add("attachments/${row.id}/same.png", "1")
            if (last != null) add("attachments/${row.id}/${freshId()}/same.png", last)
            if (exercises != null) add("exercises.json", wire.encodeToString(exercises))
            if (extra) add("../outside", "test")
        }
    }

    @Test
    fun catalogueExportBelongsToTheRequestedPetAndIncludesOnlyVideoLinks() {
        val file = File.createTempFile("exercises", ".zip")
        try {
            val row = Exercise(freshId(), sample.pet.id, "Рядом", listOf("https://example.org/v"), 1)
            zip(file, exercises = listOf(row))
            assertEquals(2, verifyExport(file, sample.pet.id))
            for (bad in listOf(
                listOf(row, row),
                listOf(row.copy(pet_id = freshId())),
                listOf(row.copy(videos = listOf("file:///secret"))),
            )) {
                zip(file, exercises = bad)
                assertThrows(IllegalArgumentException::class.java) { verifyExport(file, sample.pet.id) }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun validatesCompleteExportBeforeOpeningDestination() {
        val file = File.createTempFile("diary", ".zip")
        try {
            zip(file)
            assertEquals(2, verifyExport(file, sample.pet.id))
            assertTrue(runCatching { verifyExport(file, freshId()) }.isFailure)
            for (bytes in listOf(null, "2", "12")) {
                zip(file, bytes)
                assertTrue(runCatching { verifyExport(file, sample.pet.id) }.isFailure)
            }
            zip(file, csvId = freshId())
            assertTrue(runCatching { verifyExport(file, sample.pet.id) }.isFailure)
            zip(file, extra = true)
            assertTrue(runCatching { verifyExport(file, sample.pet.id) }.isFailure)
            file.writeBytes(file.readBytes().dropLast(20).toByteArray())
            assertTrue(runCatching { verifyExport(file, sample.pet.id) }.isFailure)
        } finally {
            file.delete()
        }
    }
}
