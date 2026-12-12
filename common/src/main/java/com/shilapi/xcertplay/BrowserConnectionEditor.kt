package com.shilapi.xcertplay

import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity

/** Coordinates the main page's draft without owning the view or the connection session. */
internal class BrowserConnectionEditor(
    val draft: BrowserConnectionDraft,
    private var baseline: BrowserConnectionDraft,
    private val canCommit: () -> Boolean,
    private val save: (BrowserConnectionDraft) -> Unit,
    private val committed: () -> Unit,
    private val settingsChanged: () -> Unit,
    private val validateFields: () -> Unit,
    private val postDelayed: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val readPersisted: (() -> BrowserConnectionDraft)? = null,
    private val saveChanged: ((BrowserConnectionDraft, BrowserConnectionDraft) -> Unit)? = null,
    private val onBlocked: (Block) -> Unit = {},
    private val onNoPending: () -> Unit = {},
) {
    sealed interface Block {
        val source: BrowserConnectionDraft.Source
        data class Invalid(override val source: BrowserConnectionDraft.Source, val messageRes: Int) : Block
        data class Conflict(override val source: BrowserConnectionDraft.Source) : Block
        data class Restored(override val source: BrowserConnectionDraft.Source) : Block
        data class PasswordReview(override val source: BrowserConnectionDraft.Source) : Block
    }

    private var disposed = false
    // Keep the persisted representation separate: OPEN can retain different draft
    // and stored passwords even though its effective connection password is empty.
    private val persistedBaseline = baseline.copy()
    // A recovered password may predate an external write, whether the recovered
    // security mode is OPEN or secured. Review it before a secured write.
    private val restoredPasswordsToReview = mutableSetOf<BrowserConnectionDraft.Source>().apply {
        if (draft.restoredFromState && draft.localPassword != persistedBaseline.localPassword)
            add(BrowserConnectionDraft.Source.LOCAL)
        if (draft.restoredFromState && draft.externalPassword != persistedBaseline.externalPassword)
            add(BrowserConnectionDraft.Source.LAN)
    }
    val restoredSelectionReplaced: Boolean = draft.restoredFromState && (
        draft.phoneAddress != baseline.phoneAddress || draft.phoneName != baseline.phoneName ||
            draft.source != baseline.source || draft.wireless != baseline.wireless ||
            draft.allTransports != baseline.allTransports
        )
    init {
        if (draft.restoredFromState) {
            // OPEN inputs can retain a transient password for a future security change,
            // although the effective connection password is empty. This retained value
            // is not itself an uncommitted change to OPEN settings.
            baseline = baseline.copy()
            if (draft.localSecurity == ManualHotspotSecurity.OPEN && baseline.localSecurity == ManualHotspotSecurity.OPEN) {
                baseline.localPassword = draft.localPassword
            }
            if (draft.externalSecurity == ManualHotspotSecurity.OPEN && baseline.externalSecurity == ManualHotspotSecurity.OPEN) {
                baseline.externalPassword = draft.externalPassword
            }
            // These choices are normally committed synchronously. A reused view or
            // Bundle cannot establish whether a differing old value was an edit or
            // another writer's newer value, so project the actual saved choices.
            draft.phoneAddress = baseline.phoneAddress
            draft.phoneName = baseline.phoneName
            draft.source = baseline.source
            draft.wireless = baseline.wireless
            draft.allTransports = baseline.allTransports
        }
    }
    // A Bundle contains the editable draft, not the original persisted comparison snapshot.
    // Recovered edits cannot be committed until the user reviews and edits that group.
    private val unconfirmedRestoredSources = BrowserConnectionDraft.Source.entries
        .filterTo(mutableSetOf()) { draft.restoredFromState && draft.hasNetworkChange(baseline, it) }
    private val applyEdit = Runnable {
        if (!disposed) { validateFields(); applyChanges() }
    }

    fun scheduleRestoredEdit() {
        if (disposed || draft == baseline) return
        val restored = unconfirmedRestoredSources.firstOrNull { draft.hasNetworkChange(baseline, it) }
        if (restored != null) onBlocked(Block.Restored(restored))
        else postDelayed(applyEdit, EDIT_DELAY_MILLIS)
    }

    /** Only a real user edit of this group acknowledges its recovered draft. */
    fun confirmRestoredEdit(source: BrowserConnectionDraft.Source, passwordEdited: Boolean = false) {
        if (!disposed) {
            unconfirmedRestoredSources.remove(source)
            if (passwordEdited) restoredPasswordsToReview.remove(source)
        }
    }

    fun scheduleEdit() {
        if (disposed) return
        remove(applyEdit)
        postDelayed(applyEdit, EDIT_DELAY_MILLIS)
    }

    // Reconcile a mode that another host path has already persisted.
    fun modePersisted() {
        baseline.wireless = draft.wireless
        baseline.allTransports = draft.allTransports
    }

    fun wirelessPersisted() { baseline.wireless = draft.wireless }

    /** Read-only preflight for UI transitions. Compare/write is not atomic across processes. */
    fun checkChanges(
        wireless: Boolean = draft.wireless,
        source: BrowserConnectionDraft.Source = draft.source,
        validateSelected: Boolean = true,
    ): Block? {
        val changed = BrowserConnectionDraft.Source.entries.filter { draft.hasNetworkChange(baseline, it) }
        for (changedSource in changed) {
            if (changedSource in unconfirmedRestoredSources) return Block.Restored(changedSource)
        }
        for (changedSource in changed) {
            val open = when (changedSource) {
                BrowserConnectionDraft.Source.LOCAL -> draft.localSecurity == ManualHotspotSecurity.OPEN
                BrowserConnectionDraft.Source.LAN -> draft.externalSecurity == ManualHotspotSecurity.OPEN
            }
            if (!open && changedSource in restoredPasswordsToReview) return Block.PasswordReview(changedSource)
        }
        for (changedSource in changed) {
            draft.validationErrorFor(changedSource)?.let { return Block.Invalid(changedSource, it) }
        }
        if (wireless && validateSelected) {
            draft.validationErrorFor(source)?.let { return Block.Invalid(source, it) }
        }
        val current = if (changed.isNotEmpty()) readPersisted?.invoke() else null
        if (current != null) {
            for (changedSource in changed) {
                if (current.hasNetworkChange(persistedBaseline, changedSource)) return Block.Conflict(changedSource)
            }
        }
        return null
    }

    fun applyChanges(validateSelected: Boolean = true): Boolean {
        remove(applyEdit)
        if (disposed || !canCommit()) return false
        if (draft == baseline) { onNoPending(); return true }
        // Do not let a mode-only preflight persist a newly selected but invalid
        // wireless source; an untouched legacy source remains usable for ALL's USB path.
        checkChanges(validateSelected = validateSelected || draft.source != baseline.source)
            ?.let { onBlocked(it); return false }
        val changed = BrowserConnectionDraft.Source.entries.filter { draft.hasNetworkChange(baseline, it) }
        if (saveChanged != null) saveChanged.invoke(draft, baseline) else save(draft)
        for (source in changed) persistedBaseline.updatePersistedNetworkFrom(draft, source)
        baseline = draft.copy()
        committed()
        settingsChanged()
        return true
    }

    fun dispose() {
        disposed = true
        remove(applyEdit)
        // A replacement page may reuse this same draft against a newly read
        // preference snapshot. Any difference must be reviewed before saving.
        draft.restoredFromState = true
    }

    private companion object { const val EDIT_DELAY_MILLIS = 400L }
}
