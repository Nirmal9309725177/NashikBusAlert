package org.cue.nashikbus.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * Background refresh of the Nashik bus stop list; runs only when the phone
 * has internet.
 *
 * A failed or empty sync never re-queues itself: the previous run reported
 * the exact error, the saved stops stay untouched, and the next daily check
 * tries again. There is no restart loop.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val force = inputData.getBoolean(KEY_FORCE, false)
        val current = StopStore.load(applicationContext)
        val fresh = current.complete && current.stops.isNotEmpty() &&
            System.currentTimeMillis() - current.updatedAt < MAX_AGE_MS
        if (fresh && !force) return Result.success()
        return try {
            StopSync.run(applicationContext)
            // Never Result.retry(): a failed run must not restart the download
            // from part 1. The daily check (or the Update button) tries again.
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.success()
        }
    }

    companion object {
        private const val KEY_FORCE = "force"
        private const val PERIODIC = "nashik-stops-periodic"
        private const val NOW = "nashik-stops-now"
        private const val MAX_AGE_MS = 3L * 24 * 60 * 60 * 1000

        private val needsInternet = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Daily check that downloads fresh data whenever internet is available and the list is older than 3 days. */
        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(1, TimeUnit.DAYS)
                .setConstraints(needsInternet)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** Starts a download as soon as internet is available. */
        fun syncNow(context: Context, force: Boolean) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(needsInternet)
                .setInputData(workDataOf(KEY_FORCE to force))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(NOW, if (force) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
        }
    }
}
