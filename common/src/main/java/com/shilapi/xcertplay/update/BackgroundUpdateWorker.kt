package com.shilapi.xcertplay.update

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.shilapi.xcertplay.CarPlayBackgroundSession
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

internal object BackgroundUpdatePolicy {
    // Five retries after the first attempt, bounded even if the receiver stays busy.
    internal const val MAX_RETRIES = 5
    fun connectionBusy(hasSession: Boolean, active: Boolean): Boolean = hasSession && !active

    /** A completed/manual check can make a previously scheduled worker unnecessary. */
    internal fun <T : Any> run(
        runAttemptCount: Int,
        gate: () -> UpdateAvailability.OpenCheckGate,
        busy: () -> Boolean,
        network: () -> T?,
        check: (T) -> UpdateCheckResult,
    ): Boolean {
        val retryAvailable = runAttemptCount < MAX_RETRIES
        when (gate()) {
            UpdateAvailability.OpenCheckGate.COMPLETE -> return false
            UpdateAvailability.OpenCheckGate.MANUAL_IN_FLIGHT -> return retryAvailable
            UpdateAvailability.OpenCheckGate.DUE -> Unit
        }
        if (busy()) return retryAvailable
        val selected = try {
            network()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (_: Exception) {
            null
        } ?: return retryAvailable
        // A manual check or channel change may win after the first gate read.
        return when (check(selected)) {
            UpdateCheckResult.Skipped, UpdateCheckResult.Superseded ->
                gate() != UpdateAvailability.OpenCheckGate.COMPLETE && retryAvailable
            else -> false
        }
    }
}

internal class BackgroundUpdateWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        if (!UpdateAvailability.updatesSupported(applicationContext)) return Result.success()
        val retry = BackgroundUpdatePolicy.run(
            runAttemptCount = runAttemptCount,
            gate = { UpdateAvailability.openCheckGate(applicationContext, System.currentTimeMillis()) },
            busy = { BackgroundUpdatePolicy.connectionBusy(CarPlayBackgroundSession.hasSession(), CarPlayBackgroundSession.active) },
            network = {
                val connectivity = applicationContext.getSystemService(ConnectivityManager::class.java)
                if (connectivity == null) null else InternetNetworkSelector.select(connectivity)
            },
            check = { network -> UpdateCheck.check(applicationContext, openConnection = network::openConnection) },
        )
        // Lookup errors remain eligible on the next app open; busy/no-route retries are bounded.
        return if (retry) Result.retry() else Result.success()
    }
}

internal object BackgroundUpdateScheduler {
    private const val TAG = "DiPlay-Update"
    private const val PERIODIC_WORK = "diplay-periodic-update-check"
    private const val OPEN_WORK = "diplay-open-update-check"

    /** A scheduler failure must not prevent the foreground entry from opening. */
    fun scheduleSafely(context: Context, scheduler: (Context) -> Unit) {
        try {
            scheduler(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (failure: Exception) {
            // The exception message may contain private paths or network details.
            val type = failure.javaClass.simpleName.filter { it.isLetterOrDigit() || it == '_' }
                .take(64).ifEmpty { "Exception" }
            Log.w(TAG, "background update scheduling unavailable type=$type")
        }
    }

    fun schedule(context: Context) {
        if (!UpdateAvailability.updatesSupported(context)) return
        val manager = WorkManager.getInstance(context.applicationContext)
        manager.cancelUniqueWork(PERIODIC_WORK)
        if (UpdateAvailability.openCheckGate(context, System.currentTimeMillis()) == UpdateAvailability.OpenCheckGate.COMPLETE) return
        val request = OneTimeWorkRequestBuilder<BackgroundUpdateWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        manager.enqueueUniqueWork(OPEN_WORK, ExistingWorkPolicy.KEEP, request)
    }
}
