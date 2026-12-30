package ru.neroops.data.sync

import android.content.Context
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.neroops.NeroApp
import ru.neroops.data.local.*
import ru.neroops.data.remote.*

private const val KEY = "profile"

internal suspend fun DiaryDao.nextSyncAt(profile: Profile): Long? {
    if (profile.retryAt > 0) return profile.retryAt
    if (!profile.writable) return null
    return operations(profile.id)
        .filter { it.afterId == null && it.phase == Phase.RETRY }
        .minOfOrNull { it.retryAt }
}

object SyncWork {
    private val connected =
        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    private fun chain(p: String) = "neroops.sync.$p"

    private fun timer(p: String) = "neroops.retry.$p"

    fun enqueue(context: Context, p: String) {
        val work =
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setInputData(workDataOf(KEY to p))
                .setConstraints(connected)
                .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(chain(p), ExistingWorkPolicy.APPEND_OR_REPLACE, work)
    }

    fun pause(context: Context, p: String) {
        WorkManager.getInstance(context).run {
            cancelUniqueWork(chain(p))
            cancelUniqueWork(timer(p))
        }
    }

    // A sleeping request must not block a newly added independent change.
    suspend fun scheduleNext(app: NeroApp, p: String) {
        val dao = app.store.dao
        val profile = dao.active()?.takeIf { it.id == p && !it.halted } ?: return
        val at = dao.nextSyncAt(profile) ?: return
        val work =
            OneTimeWorkRequestBuilder<WakeWorker>()
                .setInputData(workDataOf(KEY to p))
                .setConstraints(connected)
                .setInitialDelay(
                    maxOf(at - System.currentTimeMillis(), 1000L),
                    TimeUnit.MILLISECONDS,
                )
                .build()
        WorkManager.getInstance(app).enqueueUniqueWork(timer(p), ExistingWorkPolicy.REPLACE, work)
    }
}

class WakeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        inputData.getString(KEY)?.let { SyncWork.enqueue(applicationContext, it) }
        return Result.success()
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val app = applicationContext as NeroApp
            app.ready.await()
            val store = app.store
            val p = inputData.getString(KEY) ?: return@withContext Result.failure()
            val profile =
                store.dao.active()?.takeIf { it.id == p && !it.halted }
                    ?: return@withContext Result.success()
            if (!app.serves(profile)) return@withContext Result.success()
            try {
                val api =
                    try {
                        profile.openService()
                    } catch (_: Exception) {
                        store.update(profile) {
                            it.copy(
                                active = profile.emailExpiry() == null,
                                secret = null,
                                halted = true,
                                message = LOGIN_REQUIRED,
                            )
                        }
                        return@withContext Result.success()
                    }
                SyncEngine(store, app.files).run(profile, api)
                SyncWork.scheduleNext(app, p)
            } catch (_: StaleSession) {
                // Switching profile keeps the old queue, even if the server already replied.
            }
            Result.success()
        }
}
