package ru.neroops.data.local

import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.streamingaead.PredefinedStreamingAeadParameters
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/** Per-process key. Exports and previews are deliberately not recoverable after restart. */
internal object TemporaryFiles {
    private val aead by lazy {
        StreamingAeadConfig.register()
        KeysetHandle.generateNew(
            PredefinedStreamingAeadParameters.AES256_GCM_HKDF_1MB, RegistryConfiguration.get()
        )
            .getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)
    }

    private fun context(file: File) = "cache-v1/${file.canonicalPath}".encodeToByteArray()

    fun output(file: File): OutputStream {
        val aad = context(file)
        val stream = file.outputStream()
        try {
            return aead.newEncryptingStream(stream, aad)
        } catch (e: Exception) {
            stream.close()
            throw e
        }
    }

    fun channel(file: File): SeekableByteChannel {
        val aad = context(file)
        val source = file.inputStream().channel
        try {
            return aead.newSeekableDecryptingChannel(source, aad).apply {
                // Tink resolves the matching key on the first authenticated read.
                // ZIP readers and Android query the size before reading any data.
                read(ByteBuffer.allocate(1))
                position(0)
            }
        } catch (e: Exception) {
            source.close()
            throw e
        }
    }

    fun input(file: File): InputStream {
        val aad = context(file)
        val stream = file.inputStream()
        try {
            return aead.newDecryptingStream(stream, aad)
        } catch (e: Exception) {
            stream.close()
            throw e
        }
    }
}
