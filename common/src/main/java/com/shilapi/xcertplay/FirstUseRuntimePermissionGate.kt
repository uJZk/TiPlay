package com.shilapi.xcertplay

internal enum class RuntimePermissionLaunch { STARTED, BUSY, FAILED }

/** Fixed local owners: no credential, device, or network values enter saved state. */
internal enum class BrowserPermissionOrigin { WIRELESS_STARTUP, CAR_BLUETOOTH, IPHONE_BLUETOOTH, LOCAL_NETWORK }

/** One activity-owned gate holds at most one Android runtime permission request.
 *
 * The owner identifies the initiating operation, not the currently focused window. Opening Android's
 * permission dialog may pause the page, but does not end its outstanding system request.
 * This object is only used from the activity's main thread and does not survive recreation.
 */
internal class FirstUseRuntimePermissionGate {
    internal class Ticket internal constructor(
        val owner: Any,
        val requested: Set<String>,
    )

    internal enum class Outcome { MATCHED, CANCELLED, MISMATCH }
    internal data class Completion(val ticket: Ticket, val outcome: Outcome)

    private var pending: Ticket? = null
    val busy: Boolean get() = pending != null

    /** Acquire before writing permission history or invoking Android. */
    fun acquire(owner: Any, requested: Collection<String>): Ticket? {
        require(requested.isNotEmpty())
        if (pending != null) return null
        return Ticket(owner, requested.toSet()).also { pending = it }
    }

    /** Every callback ends this request. A mismatch must be reported as failure, never as success. */
    fun complete(result: Map<String, Boolean>): Completion? {
        val ticket = pending ?: return null
        pending = null
        return Completion(ticket, when {
            result.isEmpty() -> Outcome.CANCELLED
            result.keys == ticket.requested -> Outcome.MATCHED
            else -> Outcome.MISMATCH
        })
    }

    /** Request-specific launchers must never consume another launcher's ticket. */
    fun complete(expected: Ticket, result: Map<String, Boolean>): Completion? =
        if (pending === expected) complete(result) else null

    /** Roll back a failed synchronous launch only if its callback has not already consumed it. */
    fun cancel(ticket: Ticket): Boolean {
        if (pending !== ticket) return false
        pending = null
        return true
    }
}
