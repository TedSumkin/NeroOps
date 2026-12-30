package ru.neroops.data.local

import android.os.StatFs
import java.io.*
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import ru.neroops.data.remote.*
import ru.neroops.data.remote.DiaryApi
import ru.neroops.data.remote.checkedBody
import ru.neroops.data.remote.eventInstant

private data class Blob(val entry: String, val name: String, val size: Long, val digest: String)

private fun <T> ZipFile.checked(name: String, read: (InputStream) -> T): T {
    val item = requireNotNull(getEntry(name)) { "В архиве нет $name" }
    val crc = CRC32()
    return CheckedInputStream(getInputStream(item), crc).use {
        val result = read(it)
        require(it.read() == -1 && item.crc == crc.value) { "Нарушена целостность архива" }
        result
    }
}

// The exporter writes UTF-8 RFC 4180 rows. A note can span multiple lines
// and both the note and the payload can contain quoted commas.
private fun Reader.eachCsvRow(consume: (List<String>) -> Unit) {
    val row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var endQuote = false
    var cr = false
    while (true) {
        val next = read()
        if (next == -1) break
        val char = next.toChar()
        if (cr && char == '\n') {
            cr = false
            continue
        }
        cr = false
        if (quoted) {
            if (char == '"') {
                endQuote = true
                quoted = false
            } else field.append(char)
        } else
            when (char) {
                '"' -> {
                    if (endQuote) field.append('"') else require(field.isEmpty())
                    quoted = true
                    endQuote = false
                }
                ',',
                '\r',
                '\n' -> {
                    row.add(field.toString())
                    field.clear()
                    endQuote = false
                    if (char != ',') {
                        consume(row)
                        row.clear()
                        cr = char == '\r'
                    }
                }
                else -> {
                    require(!endQuote)
                    field.append(char)
                }
            }
    }
    require(!quoted)
    if (row.isNotEmpty() || field.isNotEmpty()) {
        row.add(field.toString())
        consume(row)
    }
}

@OptIn(ExperimentalSerializationApi::class)
fun verifyExport(file: File, petId: String): Int =
    TemporaryFiles.channel(file).use { source ->
        ZipFile.builder().setSeekableByteChannel(source).get().use { zip ->
            validate(zip, petId)
        }
    }

@OptIn(ExperimentalSerializationApi::class)
private fun validate(zip: ZipFile, petId: String): Int {
        val names =
            zip.entries
                .asSequence()
                .map { item ->
                    require(
                        !item.isDirectory &&
                            item.name.split('/').none { it in setOf("", ".", "..") || '\\' in it }
                    )
                    item.name
                }
                .toList()
        require(names.toSet().size == names.size)
        val pet = zip.checked("pet.json") { wire.decodeFromStream<Pet>(it) }
        require(pet.id == petId)
        val entries = zip.checked("entries.json") { wire.decodeFromStream<List<Entry>>(it) }
        val byId = entries.associateBy { it.checked(petId).id }.toMutableMap()
        require(byId.size == entries.size)
        var header = false
        zip.checked("entries.csv") { stream ->
            stream.bufferedReader().eachCsvRow { row ->
                if (!header) {
                    require(row == listOf("id", "type", "occurred_at", "note", "payload"))
                    header = true
                } else {
                    require(row.size == 5)
                    val expected = requireNotNull(byId.remove(row[0]))
                    require(expected.type == row[1] && expected.instant == eventInstant(row[2]))
                    require(
                        expected.note.orEmpty() == row[3] &&
                            expected.payload == wire.parseToJsonElement(row[4])
                    )
                }
            }
        }
        require(header && byId.isEmpty())
        val blobs =
            entries
                .flatMap { entry ->
                    entry.attachments.map { Blob(entry.id, it.filename, it.size_bytes, it.sha256) }
                }
                .groupingBy { it }
                .eachCount()
                .toMutableMap()
        if ("exercises.json" in names) {
            val exercises = zip.checked("exercises.json") { wire.decodeFromStream<List<Exercise>>(it) }
            require(exercises.map { it.checkedFor(petId).id }.toSet().size == exercises.size)
        }
        val paths = names - setOf("pet.json", "entries.csv", "entries.json", "exercises.json")
        for (path in paths) {
            val components = path.split('/')
            require(components.first() == "attachments" && components.size in 3..4)
            if (components.size == 4) requireUuid(components[2])
            val (size, sha) = zip.checked(path) { it.digestTo(Discard, MAX_BYTES) }
            val key = Blob(components[1], components.last(), size, sha)
            val count = requireNotNull(blobs[key]) { "Не совпали данные вложения" }
            if (count == 1) blobs.remove(key) else blobs[key] = count - 1
        }
        require(blobs.isEmpty()) { "Архив содержит не все вложения" }
        return paths.size
    }

suspend fun downloadArchive(folder: File, api: DiaryApi, petId: String): File {
    folder.mkdirs()
    val temporary = File.createTempFile("diary-", ".zip", folder)
    try {
        api.export().checkedBody().use { response ->
            // Use immediately available space. Downloading a diary must not
            // require the OS to evict other applications' caches.
            fun availableBytes() = StatFs(folder.absolutePath).availableBytes - 8L * 1024 * 1024
            val length = response.contentLength()
            var available = availableBytes()
            require(available > maxOf(0L, length)) { "Недостаточно места для архива" }
            val input = response.byteStream()
            TemporaryFiles.output(temporary).use { out ->
                val buffer = ByteArray(128 * 1024)
                var total = 0L
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n == -1) break
                    if (available < n) available = availableBytes()
                    require(available >= n) { "Недостаточно места для архива" }
                    out.write(buffer, 0, n)
                    total += n
                    available -= n
                }
                require(length < 0 || length == total) { "Загрузка прервалась" }
            }
        }
        try {
            verifyExport(temporary, petId)
        } catch (cause: Exception) {
            throw IllegalArgumentException(
                "Архив повреждён или содержит неполные данные. Повторите экспорт.",
                cause,
            )
        }
        return temporary
    } catch (e: Exception) {
        temporary.delete()
        throw e
    }
}
