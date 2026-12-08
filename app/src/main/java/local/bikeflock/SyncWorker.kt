package local.bikeflock

import android.app.Application
import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

class SyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val st = Syncer.syncNow(applicationContext, inputData.getString("reason") ?: "periodic")
        // Retry with backoff only if there's work left and the server was reachable but something failed.
        return if (!st.ok && st.pending > 0 && st.path != null) Result.retry() else Result.success()
    }

    companion object {
        private val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Sync soon (network change, new burst, button). REPLACE so a fresh trigger is not swallowed by an old retry sitting in backoff (Syncer guards against overlap). */
        fun kick(context: Context, reason: String) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(net)
                .setInputData(workDataOf("reason" to reason))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("sync-now", ExistingWorkPolicy.REPLACE, req)
        }

        fun schedulePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(net).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork("sync-periodic", ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        SshKeys.ensure()
        Thread {   // generate key on first run
            try { SshKeys.load(this) } catch (e: Throwable) { android.util.Log.e("bikeflock", "ssh key generation failed", e) }
        }.start()
        NetState.register(this)
        SyncWorker.schedulePeriodic(this)
    }
}
