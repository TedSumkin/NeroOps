package ru.neroops.data.local

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import ru.neroops.data.remote.*

fun freshId(): String = UUID.randomUUID().toString()

@Entity(tableName = "profiles")
data class Profile(
    @PrimaryKey val id: String,
    val address: String,
    val login: String,
    val petId: String,
    val petJson: String,
    val catalog: String,
    val zone: String,
    val writable: Boolean,
    val secret: String?,
    val session: String = freshId(),
    val active: Boolean = true,
    val lastFull: Long? = null,
    val revision: Long? = null,
    val halted: Boolean = false,
    val message: String? = null,
    val attempts: Int = 0,
    val retryAt: Long = 0,
    @ColumnInfo(defaultValue = "0") val blockedUntil: Long = 0,
) {
    fun pet(): Pet = wire.decodeFromString(petJson)

    companion object {
        fun from(address: String, login: String, sealed: String, diary: Bootstrap) =
            Profile(
                profileKey(address, login, diary.pet.id),
                origin(address),
                login,
                diary.pet.id,
                wire.encodeToString(diary.pet),
                wire.encodeToString(diary.entry_types),
                diary.timezone,
                diary.writable,
                sealed,
                message = if (diary.writable) null else UPDATE_REQUIRED,
            )
    }
}

@Entity(
    tableName = "entries",
    primaryKeys = ["profile", "id"],
    indices = [Index("profile", "instant")],
)
data class EntryRow(val profile: String, val id: String, val instant: Long, val body: String) {
    fun entry(): Entry = wire.decodeFromString(body)
}

fun Entry.row(profile: String) =
    EntryRow(profile, id, instant.toEpochMilli(), wire.encodeToString(this))

@Entity(tableName = "stage", primaryKeys = ["profile", "id"])
data class Staged(val profile: String, val id: String, val instant: Long, val body: String)

@kotlinx.serialization.Serializable
@Entity(
    tableName = "files",
    primaryKeys = ["profile", "id"],
    indices = [Index("profile", "parent")],
)
data class PendingFile(
    val profile: String,
    val id: String,
    val parent: String,
    val name: String,
    val mime: String,
    val size: Long,
    val sha: String,
)

enum class Change {
    CREATE,
    EDIT,
    DELETE,
    UPLOAD,
    DELETE_FILE,
    PET,
}

enum class Phase {
    PENDING,
    SENDING,
    RETRY,
    MANUAL,
    INVALID,
    CONFLICT,
}

const val PET_TARGET = "pet"

@Entity(
    tableName = "operations",
    primaryKeys = ["profile", "id"],
    indices = [Index("profile", "target"), Index("profile", "afterId")],
)
data class Operation(
    val profile: String,
    val target: String,
    val kind: Change,
    val body: String,
    val id: String = freshId(),
    val fileId: String? = null,
    val afterId: String? = null,
    val baseVersion: Long = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val phase: Phase = Phase.PENDING,
    val attempts: Int = 0,
    val retryAt: Long = 0,
    val uncertain: Boolean = false,
    val message: String? = null,
    val remote: String? = null,
) {
    fun ready(now: Long) =
        afterId == null &&
            phase in setOf(Phase.SENDING, Phase.PENDING, Phase.RETRY) &&
            retryAt <= now
}

@Entity(tableName = "reports", primaryKeys = ["profile", "period"])
data class CachedReport(
    val profile: String,
    val period: String,
    val loadedAt: Long,
    val summary: String,
    val analysis: String?,
)

@Dao
interface DiaryDao {
    @Query("SELECT * FROM walk_drafts WHERE profile=:p") fun watchWalk(p: String): Flow<WalkDraft?>

    @Query("SELECT * FROM walk_drafts WHERE profile=:p") suspend fun walk(p: String): WalkDraft?

    @Upsert suspend fun saveWalk(draft: WalkDraft)

    @Delete suspend fun removeWalk(draft: WalkDraft)

    @Query("SELECT * FROM reports WHERE profile=:p AND period=:period")
    suspend fun report(p: String, period: String): CachedReport?

    @Upsert suspend fun saveReport(item: CachedReport)

    @Query("SELECT * FROM profiles WHERE active=1 LIMIT 1") fun watchActive(): Flow<Profile?>

    @Query("SELECT * FROM profiles WHERE active=1 LIMIT 1") suspend fun active(): Profile?

    @Query("SELECT * FROM profiles WHERE id=:id") suspend fun profile(id: String): Profile?

    @Upsert suspend fun saveProfile(profile: Profile)

    @Query("UPDATE profiles SET active=0 WHERE active=1") suspend fun pauseAll()

    @Query("SELECT * FROM entries WHERE profile=:p ORDER BY instant DESC, id")
    fun watchEntries(p: String): Flow<List<EntryRow>>

    @Query("SELECT * FROM entries WHERE profile=:p ORDER BY instant DESC, id")
    suspend fun entries(p: String): List<EntryRow>

    @Query("SELECT * FROM entries WHERE profile=:p AND id=:id")
    suspend fun row(p: String, id: String): EntryRow?

    @Upsert suspend fun saveEntry(value: EntryRow)

    @Insert suspend fun insertEntry(value: EntryRow)

    @Query("DELETE FROM entries WHERE profile=:p AND id=:id")
    suspend fun removeEntry(p: String, id: String)

    @Query("SELECT * FROM operations WHERE profile=:p ORDER BY createdAt, rowid")
    fun watchOps(p: String): Flow<List<Operation>>

    @Query("SELECT * FROM operations WHERE profile=:p ORDER BY createdAt, rowid")
    suspend fun operations(p: String): List<Operation>

    @Query("SELECT * FROM operations WHERE profile=:p AND id=:id")
    suspend fun operation(p: String, id: String): Operation?

    @Query("SELECT EXISTS (SELECT 1 FROM operations WHERE profile=:p AND target=:target)")
    suspend fun pending(p: String, target: String): Boolean

    @Query("SELECT COUNT(DISTINCT target) FROM operations WHERE profile=:p")
    suspend fun pendingCount(p: String): Int

    @Query(
        "SELECT COUNT(*) FROM (SELECT DISTINCT profile,target FROM operations WHERE profile!=:p)"
    )
    fun watchOtherPending(p: String): Flow<Int>

    @Upsert suspend fun saveOp(op: Operation)

    @Query("DELETE FROM operations WHERE profile=:p AND id=:id")
    suspend fun removeOp(p: String, id: String)

    @Query("DELETE FROM operations WHERE profile=:p AND target=:target")
    suspend fun removeGroup(p: String, target: String)

    @Query(
        "UPDATE operations SET afterId=NULL, baseVersion=:version WHERE profile=:p AND afterId=:parent"
    )
    suspend fun advance(p: String, parent: String, version: Long)

    @Query("SELECT * FROM files WHERE profile=:p AND id=:id")
    suspend fun file(p: String, id: String): PendingFile?

    @Query("SELECT * FROM files WHERE profile=:p AND parent=:target")
    suspend fun pendingFiles(p: String, target: String): List<PendingFile>

    @Query("SELECT * FROM files") suspend fun files(): List<PendingFile>

    @Query("SELECT * FROM files WHERE profile=:p")
    fun watchFiles(p: String): Flow<List<PendingFile>>

    @Insert suspend fun insertFile(file: PendingFile)

    @Query("DELETE FROM files WHERE profile=:p AND id=:id")
    suspend fun removeFile(p: String, id: String)

    @Query("DELETE FROM stage WHERE profile=:p") suspend fun clearStage(p: String)

    @Insert suspend fun stage(rows: List<Staged>)

    @Query("SELECT id FROM stage WHERE profile=:p") suspend fun stagedIds(p: String): List<String>

    // Do not replace data created or edited locally during the network pass.
    @Query(
        """INSERT OR REPLACE INTO entries(profile, id, instant, body)
        SELECT profile, id, instant, body FROM stage WHERE profile=:p
        AND NOT EXISTS(SELECT 1 FROM operations o WHERE o.profile=:p AND o.target=stage.id)"""
    )
    suspend fun merge(p: String)

    @Query(
        """DELETE FROM entries WHERE profile=:p
        AND NOT EXISTS(SELECT 1 FROM operations o WHERE o.profile=:p AND o.target=entries.id)
        AND NOT EXISTS(SELECT 1 FROM stage s WHERE s.profile=:p AND s.id=entries.id)"""
    )
    suspend fun prune(p: String)
}

@Database(
    entities =
        [
            Profile::class,
            EntryRow::class,
            Operation::class,
            PendingFile::class,
            Staged::class,
            CachedReport::class,
            WalkDraft::class,
        ],
    version = 4,
    exportSchema = true,
)
abstract class DiaryDb : RoomDatabase() {
    abstract fun dao(): DiaryDao

    companion object {
        val REPORT_CACHE =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """CREATE TABLE reports (
                    profile TEXT NOT NULL, period TEXT NOT NULL, loadedAt INTEGER NOT NULL,
                    summary TEXT NOT NULL, analysis TEXT, PRIMARY KEY(profile, period))"""
                    )
                }
            }

        val RATE_LIMIT =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "ALTER TABLE profiles ADD COLUMN blockedUntil INTEGER NOT NULL DEFAULT 0"
                    )
                }
            }

        val WALK_TIMER =
            object : Migration(3, 4) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """CREATE TABLE walk_drafts (
                        profile TEXT NOT NULL PRIMARY KEY, id TEXT NOT NULL,
                        started INTEGER NOT NULL, ended INTEGER)"""
                    )
                }
            }

        fun open(context: Context, keys: StorageKeys): DiaryDb {
            protectDatabase(context.getDatabasePath(DIARY_NAME), keys.password, keys.migrating)
            return Room.databaseBuilder(context.applicationContext, DiaryDb::class.java, DIARY_NAME)
                .openHelperFactory(protectedFactory(keys.password))
                .addMigrations(REPORT_CACHE, RATE_LIMIT, WALK_TIMER)
                .build()
        }
    }
}
