package ru.neroops

import android.provider.OpenableColumns.DISPLAY_NAME
import android.provider.OpenableColumns.SIZE
import android.system.Os
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.neroops.data.local.TemporaryFiles
import ru.neroops.data.local.freshId

@RunWith(AndroidJUnit4::class)
class PreviewProviderTest {
    @Test
    fun previewReportsPlaintextSizeAndSupportsRandomAccess() {
        val app = ApplicationProvider.getApplicationContext<NeroApp>()
        runBlocking { app.ready.await() }
        val resolver = app.contentResolver
        val folder = app.cacheDir.resolve("open").apply { mkdirs() }
        val file = folder.resolve("${freshId()}.pdf")
        val segment = 1024 * 1024
        val bytes = ByteArray(2 * segment + 257) { (it % 251).toByte() }
        try {
            TemporaryFiles.output(file).use { it.write(bytes) }
            assertTrue(file.length() > bytes.size)
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
            val size = checkNotNull(resolver.query(uri, null, null, null, null)).use {
                assertTrue(it.moveToFirst())
                assertEquals(file.name, it.getString(it.getColumnIndexOrThrow(DISPLAY_NAME)))
                it.getLong(it.getColumnIndexOrThrow(SIZE))
            }
            checkNotNull(resolver.openFileDescriptor(uri, "r")).use { descriptor ->
                assertEquals(bytes.size.toLong(), descriptor.statSize)
                fun read(offset: Int, count: Int): ByteArray {
                    val buffer = ByteArray(count)
                    var consumed = 0
                    while (consumed < count) {
                        val n = Os.pread(
                            descriptor.fileDescriptor, buffer, consumed, count - consumed,
                            offset.toLong() + consumed,
                        )
                        assertTrue("Unexpected end of preview", n > 0)
                        consumed += n
                    }
                    return buffer
                }
                // Skip forward, then back across the first authenticated segment boundary.
                for (start in listOf(2 * segment - 128, segment - 128, 17)) {
                    assertArrayEquals(bytes.copyOfRange(start, start + 256), read(start, 256))
                }
                assertArrayEquals(bytes, read(0, bytes.size))
                assertEquals(descriptor.statSize, size)
            }
            checkNotNull(resolver.query(uri, arrayOf(SIZE), null, null, null)).use {
                assertTrue(it.moveToFirst())
                assertEquals(1, it.columnCount)
                assertEquals(bytes.size.toLong(), it.getLong(0))
            }
            val nested = uri.buildUpon().appendPath(file.name).build()
            assertTrue(runCatching { resolver.query(nested, null, null, null, null)?.close() }.isFailure)
            assertTrue(runCatching { resolver.openFileDescriptor(nested, "r")?.close() }.isFailure)
        } finally {
            file.delete()
        }
    }
}
