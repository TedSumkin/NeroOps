package ru.neroops

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.*
import android.os.storage.StorageManager
import android.provider.OpenableColumns.DISPLAY_NAME
import android.provider.OpenableColumns.SIZE
import android.system.ErrnoException
import android.system.OsConstants
import androidx.core.content.FileProvider
import java.io.File
import java.nio.ByteBuffer
import ru.neroops.data.local.TemporaryFiles

/** Only explicit read grants. Keep previews seekable for media and document readers. */
class PreviewProvider : FileProvider() {
    private val worker by lazy {
        Handler(HandlerThread("preview").apply { start() }.looper)
    }

    private fun previewFile(uri: Uri): File {
        val name = requireNotNull(uri.lastPathSegment)
        require(
            uri.path == "/view/$name" &&
                name.matches(Regex("[0-9a-f-]{36}\\.(jpg|png|heic|webp|pdf)"))
        )
        return File(checkNotNull(context).cacheDir, "open/$name")
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val file = previewFile(uri)
        val columns = (projection ?: arrayOf(DISPLAY_NAME, SIZE))
            .filter { it == DISPLAY_NAME || it == SIZE }
        val cursor = MatrixCursor(columns.toTypedArray(), 1)
        if (!file.isFile) return cursor
        // FileProvider reports ciphertext length. Readers need the size of the granted descriptor.
        val size = if (SIZE in columns) TemporaryFiles.channel(file).use { it.size() } else null
        val row = cursor.newRow()
        for (column in columns) {
            row.add(if (column == SIZE) size else file.name)
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r")
        val file = previewFile(uri)
        val app = checkNotNull(context)
        val storage = checkNotNull(app.getSystemService(StorageManager::class.java))
        val source = TemporaryFiles.channel(file)
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = source.size()

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                try {
                    source.position(offset)
                    val output = ByteBuffer.wrap(data, 0, size)
                    while (output.hasRemaining() && source.read(output) > 0) Unit
                    return output.position()
                } catch (e: Exception) {
                    throw ErrnoException("read", OsConstants.EIO, e)
                }
            }

            override fun onRelease() = source.close()
        }
        try {
            return storage.openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY, callback, worker,
            )
        } catch (e: Exception) {
            source.close()
            throw e
        }
    }
}
