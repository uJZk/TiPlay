package com.shilapi.xcertplay

/** Process-only operation state. Holds no Activity, View, callback, or Throwable. */
internal class DiagnosticOutcomeCoordinator {
    enum class Target { DEFAULT, DIAGNOSTIC_SWITCH }

    enum class Status {
        SUCCESS, CLEANUP_FAILED, CANCELLED, STORAGE_UNAVAILABLE, FAILED,
        CAPTURE_ACTIVE, CAPTURE_UNAVAILABLE, CLEAR_FAILED, CLEAR_UNKNOWN, STOP_UNKNOWN,
    }

    data class Outcome(
        val id: Long,
        val action: DiagnosticLogAction,
        val report: DiagnosticExportStore.SavedReport?,
        val status: Status,
        val target: Target = Target.DEFAULT,
    )

    private data class Active(
        val id: Long,
        val action: DiagnosticLogAction,
        val target: Target,
        var report: DiagnosticExportStore.SavedReport? = null,
    )

    private var nextOperation = 0L
    private var nextHost = 0L
    private var active: Active? = null
    private var pending: Outcome? = null
    private var lease: Long? = null

    /** Recreated hosts get distinct tokens; no UI object is retained here. */
    @Synchronized fun newHost(): Long = ++nextHost

    /** A pending unacknowledged result must never be overwritten by another action. */
    @Synchronized fun tryStart(action: DiagnosticLogAction, target: Target = Target.DEFAULT): Long? {
        if (active != null || pending != null) return null
        return (++nextOperation).also { active = Active(it, action, target) }
    }

    /** Call immediately after store returns, before closing staging or clearing raw capture. */
    @Synchronized fun saved(id: Long, report: DiagnosticExportStore.SavedReport): Boolean {
        val current = active?.takeIf { it.id == id } ?: return false
        if (current.report != null) return false
        current.report = report
        return true
    }

    /** Publishing the result and releasing busy are one synchronized transition. */
    @Synchronized fun complete(id: Long, status: Status): Boolean {
        val current = active?.takeIf { it.id == id } ?: return false
        pending = Outcome(current.id, current.action, current.report, status, current.target)
        active = null
        return true
    }

    @Synchronized fun isBusy(): Boolean = active != null
    @Synchronized fun hasPending(): Boolean = pending != null
    @Synchronized fun hasPending(target: Target): Boolean = pending?.target == target
    @Synchronized fun pendingId(target: Target): Long? = pending?.takeIf { it.target == target }?.id

    /** A host holds a numeric lease until it pauses or the user acknowledges. */
    @Synchronized fun claim(host: Long): Outcome? {
        if (lease != null) return null
        val result = pending ?: return null
        lease = host
        return result
    }

    @Synchronized fun release(host: Long, outcomeId: Long? = null) {
        if (lease == host && (outcomeId == null || pending?.id == outcomeId)) lease = null
    }

    @Synchronized fun acknowledge(host: Long, id: Long): Boolean {
        if (lease != host || pending?.id != id) return false
        pending = null
        lease = null
        return true
    }
}
