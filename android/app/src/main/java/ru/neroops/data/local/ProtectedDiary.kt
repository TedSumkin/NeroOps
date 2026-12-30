package ru.neroops.data.local

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper

private const val STORAGE_ALIAS = "local-storage-v1"

private fun encode(data: ByteArray) = Base64.encodeToString(data, Base64.NO_WRAP)

private fun File.isPlainDatabase(): Boolean {
    val header = "SQLite format 3\u0000".encodeToByteArray()
    return inputStream().use { it.readNBytesCompat(header.size).contentEquals(header) }
}

private fun java.io.InputStream.readNBytesCompat(count: Int): ByteArray {
    val bytes = ByteArray(count)
    java.io.DataInputStream(this).readFully(bytes)
    return bytes
}

/** A single atomic, Keystore-wrapped envelope for unrelated database and file keys. */
class StorageKeys private constructor(
    private val envelope: AtomicFile,
    private val material: ByteArray,
    val migrating: Boolean,
) {
    val fileKey = SecretKeySpec(material, 32, 32, "AES")
    val password = encode(material.copyOf(32))

    private fun persist(phase: String) {
        val sealed = Vault.seal(STORAGE_ALIAS, phase + "." + encode(material))
        val out = envelope.startWrite()
        try {
            out.write(sealed.encodeToByteArray())
            envelope.finishWrite(out)
        } catch (e: Exception) {
            envelope.failWrite(out)
            throw e
        }
        check(Vault.open(STORAGE_ALIAS, envelope.readFully().decodeToString()) ==
            phase + "." + encode(material))
    }

    fun finish() {
        if (migrating) persist("sealed")
    }

    companion object {
        fun load(context: Context): StorageKeys {
            val envelope = AtomicFile(context.noBackupFilesDir.resolve("diary-keys"))
            val db = context.getDatabasePath(DIARY_NAME)
            if (!envelope.baseFile.exists() && !File(envelope.baseFile.path + ".bak").exists()) {
                // Do not silently replace an encryption key or reset a missing journal.
                check(if (db.exists()) db.isPlainDatabase() else
                    context.filesDir.resolve("pending").walk().none { it.isFile })
                val bytes = ByteArray(64).also(SecureRandom()::nextBytes)
                return StorageKeys(envelope, bytes, true).also { it.persist("migrating") }
            }
            val decoded = Vault.open(STORAGE_ALIAS, envelope.readFully().decodeToString())
            val phase = decoded.substringBefore('.')
            val keys = Base64.decode(decoded.substringAfter('.'), Base64.NO_WRAP)
            check((phase == "migrating" || phase == "sealed") && keys.size == 64)
            if (phase == "sealed") check(db.isFile && db.length() > 0 && !db.isPlainDatabase())
            return StorageKeys(envelope, keys, phase == "migrating")
        }
    }
}

internal const val DIARY_NAME = "neroops.db"

// SQLCipher's default handler may delete a corrupt file. Never discard pending work.
private val preserve = DatabaseErrorHandler { _, error -> throw error }

private fun SQLiteDatabase.scalar(query: String): String =
    rawQuery(query, emptyArray<String>()).use {
        check(it.moveToFirst())
        it.getString(0)
    }

private fun inspectDatabase(file: File, password: String, version: Int) {
    check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && !file.isPlainDatabase())
    SQLiteDatabase.openDatabase(file.path, password, null, SQLiteDatabase.OPEN_READWRITE,
        preserve, null).use { db ->
        check(db.version == version)
        check(db.scalar("PRAGMA integrity_check") == "ok")
        check(db.scalar("PRAGMA journal_mode=DELETE").equals("delete", ignoreCase=true))
    }
}

/** Run before opening Room, in the sole app process. No reader can race the rename. */
internal fun protectDatabase(file: File, password: String, migrate: Boolean) {
    System.loadLibrary("sqlcipher")
    require(password.isNotEmpty())
    if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) {
        check(migrate)
        return
    }
    check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() > 0)
    if (!file.isPlainDatabase()) return
    check(migrate)
    val temp = File(file.path + ".encrypted")
    val staging = listOf("", "-shm", "-wal", "-journal").map { File(temp.path + it).toPath() }
    // The app owns this staging name. Refuse links and directories, including dangling links.
    check(staging.all { Files.notExists(it, NOFOLLOW_LINKS) || Files.isRegularFile(it, NOFOLLOW_LINKS) })
    staging.forEach { Files.deleteIfExists(it) }
    // ATTACH inherits OPEN_READWRITE without CREATE. Reserve only the destination,
    // exclusively and beside the original, so migration can never create a missing source.
    Files.createFile(temp.toPath())
    try {
        val version = SQLiteDatabase.openDatabase(
            file.path, byteArrayOf(), null, SQLiteDatabase.OPEN_READWRITE, preserve, null
        ).use { old ->
            check(old.version in 1..4)
            // Checkpoint committed WAL frames before replacing the main file.
            check(old.scalar("PRAGMA journal_mode=DELETE").equals("delete", ignoreCase=true))
            check(old.scalar("PRAGMA integrity_check") == "ok")
            old.execSQL("ATTACH DATABASE ? AS encrypted KEY ?", arrayOf<Any>(temp.path, password))
            try {
                old.rawQuery("SELECT sqlcipher_export('encrypted')", emptyArray<String>()).use {
                    check(it.moveToFirst())
                }
                old.execSQL("PRAGMA encrypted.user_version = ${old.version}")
            } finally {
                old.execSQL("DETACH DATABASE encrypted")
            }
            old.version
        }
        inspectDatabase(temp, password, version)
        check(listOf(file,temp).all { db ->
            listOf("-shm", "-wal", "-journal").none { File(db.path + it).exists() }
        })
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING)
    } finally {
        staging.forEach { Files.deleteIfExists(it) }
    }
}

internal fun protectedFactory(password: String) = SupportSQLiteOpenHelper.Factory { config ->
    val callback = config.callback
    object : SQLiteOpenHelper(
        config.context, config.name, password.encodeToByteArray(), null, callback.version,
        0, preserve, null, false
    ) {
        override fun onCreate(db: SQLiteDatabase) = callback.onCreate(db)
        override fun onUpgrade(db: SQLiteDatabase, oldVersion:Int, newVersion:Int) =
            callback.onUpgrade(db, oldVersion, newVersion)
        override fun onDowngrade(db: SQLiteDatabase, oldVersion:Int, newVersion:Int) =
            callback.onDowngrade(db, oldVersion, newVersion)
        override fun onConfigure(db: SQLiteDatabase) {
            check(db.scalar("PRAGMA quick_check") == "ok")
            callback.onConfigure(db)
        }
        override fun onOpen(db: SQLiteDatabase) = callback.onOpen(db)
    }
}
