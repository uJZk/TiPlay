package com.shilapi.xcertplay.update

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Calendar

/** Durable metadata only. APK downloads always remain an explicit foreground action. */
internal object UpdateAvailability {
    private const val PREFERENCES = "diplay_update_availability"
    private const val TAG = "tag"
    private const val APK_NAME = "apk_name"
    private const val APK_URL = "apk_url"
    private const val CHECKSUMS_URL = "checksums_url"
    private const val LAST_ATTEMPT_MILLIS = "last_attempt_millis"
    private const val BACKGROUND_CHECKS = "background_checks"
    private const val LAST_RESULT = "last_result"
    private const val LAST_RESULT_MILLIS = "last_result_millis"
    private const val LAST_INSTALL = "last_install"
    private const val LAST_INSTALL_MILLIS = "last_install_millis"
    private const val CHANNEL = "channel"
    private const val REVISION = "revision"
    private const val CACHE_CHANNEL = "cache_channel"
    private const val LAST_CHECK_CHANNEL = "last_check_channel"
    private var requestSerial = 0L
    private var lastAcceptedSerial = 0L
    private var lastAcceptedFailed = false
    // Process-local: only live UI actions use this token, and none survive process death.
    private var channelChangeSerial = 0L
    internal data class ChannelSnapshot(val channel: UpdateChannel, val changeSerial: Long)
    private var manualSerial: Long? = null
    internal data class CheckTicket(val serial: Long, val channel: UpdateChannel)
    internal data class RequestSnapshot(val channel: ChannelSnapshot, val serial: Long)

    internal const val CHECK_INTERVAL_MILLIS = 24L * 60 * 60 * 1000

    /** Release APKs cannot update debuggable builds with a different app ID/signing key. */
    fun updatesSupported(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    /** Delivers a change signal on the main thread; callers must reread the current cache. */
    fun listen(context: Context, changed: () -> Unit): AutoCloseable {
        val prefs = preferences(context)
        val active = AtomicBoolean(true)
        val main = Handler(Looper.getMainLooper())
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == REVISION) main.post { if (active.get()) changed() }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable {
            active.set(false)
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    // Called under the same lock as the corresponding cache update.
    private fun nextRevision(context: Context): Long = preferences(context).getLong(REVISION, 0L) + 1

    @Synchronized fun channel(context: Context): UpdateChannel {
        val stored = preferences(context).getString(CHANNEL, null)
        if (stored == UpdateChannel.STABLE.name) return UpdateChannel.STABLE
        if (stored == UpdateChannel.BETA.name) return UpdateChannel.BETA
        val installed = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (_: Exception) {
            ""
        }
        return if (UpdateVersion.isPrerelease(installed)) UpdateChannel.BETA else UpdateChannel.STABLE
    }

    /** Channel and serial are sampled under the same lock as setChannel. */
    @Synchronized internal fun channelSnapshot(context: Context): ChannelSnapshot =
        ChannelSnapshot(channel(context), channelChangeSerial)

    @Synchronized internal fun requestSnapshot(context: Context): RequestSnapshot =
        RequestSnapshot(channelSnapshot(context), lastAcceptedSerial)

    internal data class RenderSnapshot(val request: RequestSnapshot, val release: UpdateRelease?)

    /** UI identity and cache are observed under the same serialization lock. */
    @Synchronized internal fun renderSnapshot(context: Context, installedVersion: String): RenderSnapshot {
        val release = available(context, installedVersion)
        return RenderSnapshot(requestSnapshot(context), release)
    }

    @Synchronized internal fun latestCompletionFailed(context: Context): Pair<RequestSnapshot, Boolean> =
        RequestSnapshot(channelSnapshot(context), lastAcceptedSerial) to lastAcceptedFailed

    @Synchronized fun setChannel(context: Context, channel: UpdateChannel) {
        val changed = channel(context) != channel
        val edit = preferences(context).edit().putString(CHANNEL, channel.name)
        if (changed) {
            channelChangeSerial++
            requestSerial++
            manualSerial = null
            edit.putLong(REVISION, nextRevision(context))
            edit.remove(TAG).remove(APK_NAME).remove(APK_URL).remove(CHECKSUMS_URL).remove(CACHE_CHANNEL)
                .remove(LAST_ATTEMPT_MILLIS).remove(LAST_CHECK_CHANNEL)
        }
        edit.apply()
    }

    internal enum class OpenCheckGate { DUE, COMPLETE, MANUAL_IN_FLIGHT }

    @Synchronized internal fun openCheckGate(context: Context, now: Long): OpenCheckGate {
        if (!updatesSupported(context)) return OpenCheckGate.COMPLETE
        val prefs = preferences(context)
        val previous = prefs.getLong(LAST_ATTEMPT_MILLIS, 0L)
        val due = previous <= 0L || prefs.getString(LAST_CHECK_CHANNEL, null) != channel(context).name ||
            !sameLocalDay(previous, now)
        if (!due) return OpenCheckGate.COMPLETE
        return if (manualSerial != null) OpenCheckGate.MANUAL_IN_FLIGHT else OpenCheckGate.DUE
    }

    @Synchronized internal fun shouldScheduleOpenCheck(context: Context, now: Long): Boolean =
        openCheckGate(context, now) == OpenCheckGate.DUE

    @Synchronized internal fun beginCheck(context: Context, now: Long, force: Boolean,
        expectedSnapshot: ChannelSnapshot? = null): CheckTicket? {
        if (!updatesSupported(context)) return null
        if (expectedSnapshot != null && channelSnapshot(context) != expectedSnapshot) return null
        if (!force && !shouldScheduleOpenCheck(context, now)) return null
        val selectedChannel = channel(context)
        val ticket = CheckTicket(++requestSerial, selectedChannel)
        if (force) manualSerial = ticket.serial
        return ticket
    }

    /** Retire only this check's in-flight gate without recording a completed lookup. */
    @Synchronized internal fun abortCheck(ticket: CheckTicket) {
        if (manualSerial == ticket.serial) manualSerial = null
    }

    @Synchronized internal fun finishCheck(context: Context, ticket: CheckTicket, now: Long,
                                            release: UpdateRelease?, failed: Boolean): Boolean {
        if (manualSerial == ticket.serial) manualSerial = null
        if (ticket.serial != requestSerial || ticket.channel != channel(context)) return false
        val edit = preferences(context).edit().putLong(REVISION, nextRevision(context))
        if (failed) {
            edit.putString(LAST_RESULT, "check failed").putLong(LAST_RESULT_MILLIS, now).apply()
            lastAcceptedSerial = ticket.serial
            lastAcceptedFailed = true
            return true
        }
        edit.putLong(LAST_ATTEMPT_MILLIS, now)
            .putString(LAST_CHECK_CHANNEL, ticket.channel.name)
            .putString(LAST_RESULT, if (release == null) "no update available" else "update available")
            .putLong(LAST_RESULT_MILLIS, now)
        if (release == null) edit.remove(TAG).remove(APK_NAME).remove(APK_URL).remove(CHECKSUMS_URL).remove(CACHE_CHANNEL)
        else edit.putString(CACHE_CHANNEL, ticket.channel.name).putString(TAG, release.tagName).putString(APK_NAME, release.apkName)
            .putString(APK_URL, release.apkUrl).putString(CHECKSUMS_URL, release.checksumsUrl)
        edit.apply()
        lastAcceptedSerial = ticket.serial
        lastAcceptedFailed = false
        return true
    }

    private fun sameLocalDay(first: Long, second: Long): Boolean {
        val a = Calendar.getInstance().apply { timeInMillis = first }
        val b = Calendar.getInstance().apply { timeInMillis = second }
        return a.get(Calendar.ERA) == b.get(Calendar.ERA) && a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    }

    fun backgroundChecksEnabled(context: Context): Boolean =
        preferences(context).getBoolean(BACKGROUND_CHECKS, true)

    fun saveBackgroundChecksEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(BACKGROUND_CHECKS, enabled).apply()
    }

    @Synchronized fun available(context: Context, installedVersion: String): UpdateRelease? {
        if (!updatesSupported(context)) return null
        val values = preferences(context)
        if (values.getString(CACHE_CHANNEL, null) != channel(context).name) {
            clear(context)
            return null
        }
        val release = UpdateRelease(
            tagName = values.getString(TAG, null) ?: return null,
            apkName = values.getString(APK_NAME, null) ?: return null,
            apkUrl = values.getString(APK_URL, null) ?: return null,
            checksumsUrl = values.getString(CHECKSUMS_URL, null) ?: return null,
        )
        if (UpdateVersion.isNewer(release.tagName, installedVersion)) return release
        clear(context)
        return null
    }

    /** Reject a result or APK retained from a different channel or superseded check. */
    @Synchronized fun isCurrent(context: Context, channel: UpdateChannel, installedVersion: String, release: UpdateRelease): Boolean =
        channel(context) == channel && available(context, installedVersion) == release

    /** Sample channel revision and selected release under one lock, including A→B→A changes. */
    @Synchronized internal fun isCurrent(context: Context, snapshot: ChannelSnapshot,
                                         installedVersion: String, release: UpdateRelease): Boolean =
        channelSnapshot(context) == snapshot && isCurrent(context, snapshot.channel, installedVersion, release)

    @Synchronized fun save(context: Context, release: UpdateRelease) {
        preferences(context).edit()
            .putString(CACHE_CHANNEL, channel(context).name)
            .putString(TAG, release.tagName)
            .putString(APK_NAME, release.apkName)
            .putString(APK_URL, release.apkUrl)
            .putString(CHECKSUMS_URL, release.checksumsUrl)
            .apply()
    }

    @Synchronized fun clear(context: Context) {
        preferences(context).edit()
            .remove(TAG)
            .remove(APK_NAME)
            .remove(APK_URL)
            .remove(CHECKSUMS_URL)
            .remove(CACHE_CHANNEL)
            .apply()
    }

    fun shouldCheck(context: Context, nowMillis: Long): Boolean {
        val lastAttempt = preferences(context).getLong(LAST_ATTEMPT_MILLIS, 0L)
        return lastAttempt <= 0L || nowMillis < lastAttempt || nowMillis - lastAttempt >= CHECK_INTERVAL_MILLIS
    }

    @Synchronized fun recordAttempt(context: Context, nowMillis: Long) {
        preferences(context).edit().putLong(LAST_ATTEMPT_MILLIS, nowMillis).apply()
    }

    fun recordResult(context: Context, nowMillis: Long, result: String) {
        preferences(context).edit().putString(LAST_RESULT, result).putLong(LAST_RESULT_MILLIS, nowMillis).apply()
    }

    fun recordInstall(context: Context, nowMillis: Long, outcome: String) {
        preferences(context).edit().putString(LAST_INSTALL, outcome).putLong(LAST_INSTALL_MILLIS, nowMillis).apply()
    }

    /** One diagnostic line. Ages are relative so the report needs no clock or locale. */
    fun report(context: Context, nowMillis: Long): String {
        val values = preferences(context)
        fun age(key: String) = values.getLong(key, 0L).takeIf { it > 0L }
            ?.let { "${(nowMillis - it).coerceAtLeast(0L) / 60_000} min ago" } ?: "never"
        return "Update check: lastSuccess=${age(LAST_ATTEMPT_MILLIS)}; cachedRelease=${values.getString(TAG, null) ?: "none"}; " +
            "lastResult=${values.getString(LAST_RESULT, null) ?: "none"} (${age(LAST_RESULT_MILLIS)}); " +
            "lastInstall=${values.getString(LAST_INSTALL, null) ?: "none"} (${age(LAST_INSTALL_MILLIS)})"
    }

    @Synchronized internal fun clearAllForTest(context: Context) {
        channelChangeSerial++
        requestSerial++
        lastAcceptedSerial = requestSerial
        lastAcceptedFailed = false
        manualSerial = null
        preferences(context).edit().clear().commit()
    }
}
