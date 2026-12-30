package ru.neroops

import android.net.Uri
import android.os.*
import android.os.storage.StorageManager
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

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val app = checkNotNull(context)
        val name = requireNotNull(uri.lastPathSegment)
        require(mode == "r" && uri.path == "/view/$name" &&
            name.matches(Regex("[0-9a-f-]{36}\\.(jpg|png|heic|webp|pdf)")))
        val storage = checkNotNull(app.getSystemService(StorageManager::class.java))
        val source = TemporaryFiles.channel(File(app.cacheDir, "open/$name"))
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
