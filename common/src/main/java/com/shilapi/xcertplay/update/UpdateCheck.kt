package com.shilapi.xcertplay.update

import android.content.Context
import java.net.URL
import java.net.URLConnection
import java.util.concurrent.CancellationException

internal sealed interface UpdateCheckResult {
    data class Available(val release: UpdateRelease) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data object Failed : UpdateCheckResult
    data object Skipped : UpdateCheckResult
    data object Superseded : UpdateCheckResult
}

internal data class UpdateCheckOutcome(
    val result: UpdateCheckResult,
    val ticket: UpdateAvailability.CheckTicket?,
)

/** Synchronous; call from a worker or other background thread. */
internal object UpdateCheck {
    fun check(
        context: Context,
        force: Boolean = false,
        expectedSnapshot: UpdateAvailability.ChannelSnapshot? = null,
        openConnection: (URL) -> URLConnection = { it.openConnection() },
    ): UpdateCheckResult = checkDetailed(context, force, expectedSnapshot, openConnection).result

    /** The ticket identifies even a failed lookup after it leaves the worker. */
    fun checkDetailed(
        context: Context,
        force: Boolean = false,
        expectedSnapshot: UpdateAvailability.ChannelSnapshot? = null,
        openConnection: (URL) -> URLConnection = { it.openConnection() },
    ): UpdateCheckOutcome {
        val ticket = UpdateAvailability.beginCheck(context, System.currentTimeMillis(), force, expectedSnapshot)
            ?: return UpdateCheckOutcome(UpdateCheckResult.Skipped, null)
        return try {
            val lookup = try {
                val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
                    ?: error("Installed version unavailable")
                if (UpdateVersion.compare(version, version) == null) error("Installed version unavailable")
                Result.success(UpdateReleaseLookup.latest(version, "TiPlay/$version", openConnection, ticket.channel))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (interrupted: InterruptedException) {
                throw interrupted
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            val release = lookup.getOrNull()
            val accepted = UpdateAvailability.finishCheck(context, ticket, System.currentTimeMillis(), release, lookup.isFailure)
            if (!accepted) UpdateCheckOutcome(UpdateCheckResult.Superseded, ticket)
            else if (lookup.isFailure) UpdateCheckOutcome(UpdateCheckResult.Failed, ticket)
            else UpdateCheckOutcome(if (release == null) UpdateCheckResult.UpToDate else UpdateCheckResult.Available(release), ticket)
        } catch (interrupted: InterruptedException) {
            // Includes interruption while committing the accepted result, not just network I/O.
            Thread.currentThread().interrupt()
            throw interrupted
        } finally {
            // Cancellation, interruption and fatal errors must not leave a manual gate stuck.
            // An older ticket may not release a newer manual request.
            UpdateAvailability.abortCheck(ticket)
        }
    }
}
