package dev.durandal.treni

import android.app.Application
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class App : Application() {
    val repo by lazy { Repo(filesDir, onChange = ::syncSoon) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var soon: Job? = null

    fun syncNow() {
        scope.launch { repo.sync() }
    }

    /** Сразу, если есть сеть. Запасная задача доделает, даже если приложение закрыли. */
    @Synchronized
    private fun syncSoon() {
        if (repo.state.value.connection == null) return
        soon?.cancel()
        soon = scope.launch {
            delay(1500)
            // Отдельно: новая правка не должна прервать уже идущий обмен
            syncNow()
        }
        val work = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .setInitialDelay(15, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(this).enqueueUniqueWork("sync", ExistingWorkPolicy.REPLACE, work)
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repo = (applicationContext as App).repo
        if (repo.state.value.dirty.isEmpty()) return Result.success()
        val result = repo.sync()
        return if (result is SyncState.Failed && result.retry && runAttemptCount < 10) Result.retry()
        else Result.success()
    }
}
