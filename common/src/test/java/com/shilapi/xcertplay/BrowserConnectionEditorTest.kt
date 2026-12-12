package com.shilapi.xcertplay

import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import org.junit.Assert.*
import org.junit.Test

class BrowserConnectionEditorTest {
    private class Scheduler {
        var action: Runnable? = null
        var delay: Long? = null
        fun post(task: Runnable, delayMillis: Long) { action = task; delay = delayMillis }
        fun remove(task: Runnable) { if (action === task) action = null }
        fun run() { val task = requireNotNull(action); action = null; task.run() }
    }

    private fun draft() = BrowserConnectionDraft(
        wireless = true,
        source = BrowserConnectionDraft.Source.LOCAL,
        localSsid = "Local",
        localPassword = "local-pass",
        localSecurity = ManualHotspotSecurity.WPA2,
        externalSsid = "LAN",
        externalPassword = "lan-pass1",
        externalSecurity = ManualHotspotSecurity.WPA2,
    )

    @Test fun debounceWaitsForAllEditedSourcesToBecomeValid() {
        val current = draft()
        val scheduler = Scheduler()
        val events = mutableListOf<String>()
        var saved: BrowserConnectionDraft? = null
        val editor = BrowserConnectionEditor(current, current.copy(), { true },
            { saved = it.copy(); events.add("save") }, { events.add("committed") },
            { events.add("changed") }, { events.add("validate") }, scheduler::post, scheduler::remove)

        current.localSsid = "First edit"
        editor.scheduleEdit()
        current.localSsid = "Last edit"
        current.externalSsid = "" // An invalid edited inactive source must not overwrite storage.
        editor.scheduleEdit()
        assertEquals(400L, scheduler.delay)
        assertNull(saved)
        scheduler.run()
        assertNull(saved)
        assertEquals(listOf("validate"), events)
        current.externalSsid = "LAN edited"
        editor.scheduleEdit()
        scheduler.run()
        assertEquals("Last edit", saved?.localSsid)
        assertEquals("LAN edited", saved?.externalSsid)
        assertEquals(listOf("validate", "validate", "save", "committed", "changed"), events)
        assertNull(scheduler.action)
        editor.applyChanges()
        assertEquals(5, events.size)
    }

    @Test fun invalidDraftStaysUncommittedAndValidEditCanFlush() {
        val current = draft()
        val scheduler = Scheduler()
        val events = mutableListOf<String>()
        val editor = BrowserConnectionEditor(current, current.copy(), { true },
            { events.add("save") }, { events.add("committed") },
            { events.add("changed") }, { events.add("validate") }, scheduler::post, scheduler::remove)
        current.localSsid = ""
        editor.scheduleEdit()
        scheduler.run()
        assertEquals(listOf("validate"), events)
        current.localSsid = "Restored"
        editor.scheduleEdit()
        editor.applyChanges()
        assertNull(scheduler.action)
        assertEquals(listOf("validate", "save", "committed", "changed"), events)
    }

    @Test fun restoredEditsAndDisposalPreservePendingWorkSemantics() {
        val baseline = draft()
        val current = baseline.copy(localSsid = "Restored")
        val scheduler = Scheduler()
        var saves = 0
        val editor = BrowserConnectionEditor(current, baseline, { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove)
        editor.scheduleRestoredEdit()
        assertEquals(400L, scheduler.delay)
        editor.dispose()
        assertNull(scheduler.action)
        assertEquals(0, saves)
    }

    @Test fun bundleRestoredNetworkDoesNotAutoSaveOverPossiblyNewerCredentials() {
        val persistedAfterRecreation = draft().copy(localSsid = "Newer external value")
        val current = persistedAfterRecreation.copy(localSsid = "Restored pending value").apply {
            restoredFromState = true
        }
        val scheduler = Scheduler()
        val blocked = mutableListOf<BrowserConnectionEditor.Block>()
        var saves = 0
        val editor = BrowserConnectionEditor(current, persistedAfterRecreation.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove, readPersisted = { persistedAfterRecreation.copy() },
            onBlocked = { blocked += it })
        editor.scheduleRestoredEdit()
        assertNull("restored credentials must not be scheduled for automatic save", scheduler.action)
        assertEquals(BrowserConnectionEditor.Block.Restored(BrowserConnectionDraft.Source.LOCAL), blocked.single())
        assertFalse(editor.applyChanges())
        assertEquals(0, saves)
        current.localSsid = "Reviewed local value"
        editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LOCAL)
        assertTrue(editor.applyChanges())
        assertEquals(1, saves)
    }

    @Test fun acknowledgingOneRestoredNetworkDoesNotConfirmTheOther() {
        val persisted = draft()
        val current = persisted.copy(localSsid = "Restored local", externalSsid = "Restored LAN").apply {
            restoredFromState = true
        }
        val scheduler = Scheduler()
        var saves = 0
        val editor = BrowserConnectionEditor(current, persisted.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove)
        editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LOCAL)
        assertEquals(BrowserConnectionEditor.Block.Restored(BrowserConnectionDraft.Source.LAN), editor.checkChanges())
        assertFalse(editor.applyChanges())
        assertEquals(0, saves)
        editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LAN)
        assertTrue(editor.applyChanges())
        assertEquals(1, saves)
    }

    @Test fun restoredChoicesUsePersistedValuesWithoutCreatingAFalsePendingBlock() {
        val persisted = draft()
        val current = persisted.copy(phoneName = "Restored phone").apply { restoredFromState = true }
        val scheduler = Scheduler()
        val editor = BrowserConnectionEditor(current, persisted.copy(), { true }, {}, {}, {}, {},
            scheduler::post, scheduler::remove)
        assertTrue(editor.restoredSelectionReplaced)
        editor.scheduleRestoredEdit()
        assertNull(scheduler.action)
        assertEquals(persisted.phoneName, current.phoneName)
        assertNull(editor.checkChanges())
    }

    @Test fun restoringDraftProjectsNewerSavedChoicesButKeepsNetworkEditsForReview() {
        val previous = draft().copy(wireless = false, phoneAddress = "synthetic-old", phoneName = "Old phone")
        val current = previous.copy(localSsid = "Pending network").apply { restoredFromState = true }
        val persisted = previous.copy(wireless = true, allTransports = true,
            source = BrowserConnectionDraft.Source.LAN, phoneAddress = "synthetic-new", phoneName = "New phone")
        val scheduler = Scheduler()
        val blocked = mutableListOf<BrowserConnectionEditor.Block>()
        var saves = 0
        val editor = BrowserConnectionEditor(current, persisted.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove, onBlocked = { blocked += it })
        assertTrue(editor.restoredSelectionReplaced)
        assertEquals(persisted.phoneAddress, current.phoneAddress)
        assertEquals(persisted.phoneName, current.phoneName)
        assertEquals(persisted.source, current.source)
        assertEquals(persisted.wireless, current.wireless)
        assertEquals(persisted.allTransports, current.allTransports)
        assertEquals("Pending network", current.localSsid)
        editor.scheduleRestoredEdit()
        assertNull(scheduler.action)
        assertEquals(BrowserConnectionEditor.Block.Restored(BrowserConnectionDraft.Source.LOCAL), blocked.single())
        assertEquals(0, saves)
    }

    @Test fun separatelySavedModeUpdatesOnlyItsBaselineAndRetainsOtherChanges() {
        val current = draft()
        val scheduler = Scheduler()
        var saves = 0
        val editor = BrowserConnectionEditor(current, current.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove)
        current.wireless = false
        current.allTransports = true
        editor.modePersisted()
        editor.applyChanges()
        assertEquals(0, saves)
        current.localSsid = "Pending"
        editor.applyChanges()
        assertEquals(1, saves)
        current.wireless = true
        editor.wirelessPersisted()
        editor.applyChanges()
        assertEquals(1, saves)
    }

    @Test fun blockedCommitCancelsTimerWithoutSavingOrChangingBaseline() {
        val current = draft()
        val scheduler = Scheduler()
        var permitted = false
        var saves = 0
        val editor = BrowserConnectionEditor(current, current.copy(), { permitted }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove)
        current.localSsid = "Pending"
        editor.scheduleEdit()
        editor.applyChanges()
        assertNull(scheduler.action)
        assertEquals(0, saves)
        permitted = true
        editor.applyChanges()
        assertEquals(1, saves)
    }
    @Test fun disposedEditorRejectsStaleTimerAndSchedulingButReplacementCanFlush() {
        val current = draft()
        val scheduler = Scheduler()
        val events = mutableListOf<String>()
        val baseline = current.copy()
        val old = BrowserConnectionEditor(current, baseline, { true },
            { events.add("save") }, { events.add("committed") }, { events.add("changed") },
            { events.add("validate") }, scheduler::post, scheduler::remove)
        current.localSsid = "Pending"
        old.scheduleEdit()
        val stale = requireNotNull(scheduler.action)
        old.dispose()
        stale.run() // Simulate a task already dequeued when the page was disposed.
        old.scheduleEdit()
        old.scheduleRestoredEdit()
        old.applyChanges()
        assertNull(scheduler.action)
        assertTrue(events.isEmpty())

        val replacement = BrowserConnectionEditor(current, baseline.copy(), { true },
            { events.add("save") }, { events.add("committed") }, { events.add("changed") },
            { events.add("validate") }, scheduler::post, scheduler::remove)
        replacement.scheduleRestoredEdit()
        assertNull(scheduler.action)
        assertFalse(replacement.applyChanges())
        current.localSsid = "Reviewed pending"
        replacement.confirmRestoredEdit(BrowserConnectionDraft.Source.LOCAL)
        assertTrue(replacement.applyChanges()) // The live page saves only after an explicit edit.
        assertNull(scheduler.action)
        assertEquals(listOf("save", "committed", "changed"), events)
    }

    @Test fun reusedUneditedDraftCannotAutomaticallyOverwriteNewerExternalValues() {
        val original = draft()
        val current = original.copy()
        val scheduler = Scheduler()
        val old = BrowserConnectionEditor(current, original.copy(), { true }, {}, {}, {}, {},
            scheduler::post, scheduler::remove)
        old.dispose()
        val newer = original.copy(localSsid = "Changed by another writer")
        var saves = 0
        val blocked = mutableListOf<BrowserConnectionEditor.Block>()
        val replacement = BrowserConnectionEditor(current, newer.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove, readPersisted = { newer.copy() }, onBlocked = { blocked += it })
        replacement.scheduleRestoredEdit()
        assertNull(scheduler.action)
        assertEquals(BrowserConnectionEditor.Block.Restored(BrowserConnectionDraft.Source.LOCAL), blocked.single())
        assertFalse(replacement.applyChanges())
        assertEquals(0, saves)
    }

    @Test fun reusingAnUnchangedDraftDoesNotCreateAFalseRestoreBlock() {
        val original = draft()
        val current = original.copy()
        val scheduler = Scheduler()
        val old = BrowserConnectionEditor(current, original.copy(), { true }, {}, {}, {}, {},
            scheduler::post, scheduler::remove)
        old.dispose()
        var blocked = 0
        val replacement = BrowserConnectionEditor(current, original.copy(), { true }, {}, {}, {}, {},
            scheduler::post, scheduler::remove, onBlocked = { blocked++ })
        assertFalse(replacement.restoredSelectionReplaced)
        replacement.scheduleRestoredEdit()
        assertNull(scheduler.action)
        assertNull(replacement.checkChanges())
        assertTrue(replacement.applyChanges())
        assertEquals(0, blocked)
    }

    @Test fun usbInvalidNetworkDraftBlocksWholeCommitAndStaysPending() {
        val initial = draft().copy(wireless = false)
        val current = initial.copy()
        val scheduler = Scheduler()
        var saves = 0
        val blocked = mutableListOf<BrowserConnectionEditor.Block>()
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove, onBlocked = { blocked += it })
        current.localSsid = ""
        current.externalSsid = "LAN changed"
        editor.applyChanges()
        assertEquals(0, saves)
        assertTrue(blocked.single() is BrowserConnectionEditor.Block.Invalid)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, blocked.single().source)
        current.localSsid = "Local fixed"
        editor.applyChanges()
        assertEquals(1, saves) // The earlier LAN edit was never incorrectly marked saved.
    }

    @Test fun revertingBlockedEditNotifiesNoPendingWithoutSavingOrReconnecting() {
        val initial = draft()
        val current = initial.copy()
        val scheduler = Scheduler()
        var blocked = 0
        var noPending = 0
        var saves = 0
        var committed = 0
        var changed = 0
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, { saves++ }, { committed++ },
            { changed++ }, {}, scheduler::post, scheduler::remove,
            onBlocked = { blocked++ }, onNoPending = { noPending++ })
        current.localSsid = ""
        assertFalse(editor.applyChanges())
        assertEquals(1, blocked)
        current.localSsid = initial.localSsid
        assertTrue(editor.applyChanges())
        assertEquals(1, noPending)
        assertEquals(0, saves)
        assertEquals(0, committed)
        assertEquals(0, changed)
    }

    @Test fun unchangedInvalidNetworkDoesNotBlockUsbNonNetworkChanges() {
        val initial = draft().copy(wireless = false, localSsid = "")
        val current = initial.copy(phoneName = "New phone")
        val scheduler = Scheduler()
        var saves = 0
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove)
        assertNull(editor.checkChanges())
        editor.applyChanges()
        assertEquals(1, saves)
    }

    @Test fun modePreflightCanIgnoreUntouchedLegacyInvalidNetworkButNotEditedInvalidNetwork() {
        val initial = draft().copy(wireless = false, localSsid = "")
        val current = initial.copy()
        val scheduler = Scheduler()
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, {}, {}, {}, {},
            scheduler::post, scheduler::remove)
        assertNull(editor.checkChanges(wireless = true, validateSelected = false))
        assertTrue(editor.checkChanges(wireless = true) is BrowserConnectionEditor.Block.Invalid)
        current.localPassword = "short"
        val invalid = editor.checkChanges(wireless = true, validateSelected = false)
        assertTrue(invalid is BrowserConnectionEditor.Block.Invalid)
        assertEquals(BrowserConnectionDraft.Source.LOCAL, invalid?.source)
    }

    @Test fun modeCommitAllowsAllWithUnchangedLegacyNetworkButDoesNotPersistNewInvalidSource() {
        val initial = draft().copy(wireless = false, localSsid = "", externalSsid = "")
        val current = initial.copy(allTransports = true, wireless = true)
        val scheduler = Scheduler()
        var saves = 0
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove)
        assertTrue(editor.applyChanges(validateSelected = false))
        assertEquals(1, saves)
        current.source = BrowserConnectionDraft.Source.LAN
        assertFalse(editor.applyChanges(validateSelected = false))
        assertEquals(1, saves)
        current.externalSsid = "Configured LAN"
        assertTrue(editor.applyChanges(validateSelected = false))
        assertEquals(2, saves)
    }

    @Test fun selectedSourceValidationAllowsOpeningUnconfiguredSourceWithoutPretendingItWasSaved() {
        val initial = draft().copy(externalSsid = "")
        val current = initial.copy()
        val scheduler = Scheduler()
        var saves = 0
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove)
        assertNull(editor.checkChanges(source = BrowserConnectionDraft.Source.LAN, validateSelected = false))
        current.source = BrowserConnectionDraft.Source.LAN
        assertFalse(editor.applyChanges())
        assertEquals(0, saves)
        current.externalSsid = "Configured LAN"
        assertTrue(editor.applyChanges())
        assertEquals(1, saves)
    }

    @Test fun changedGroupConflictBlocksCommitUntilStoredValueMatchesBaseline() {
        val initial = draft()
        val current = initial.copy(localSsid = "Edited")
        var stored = initial.copy(localSsid = "Changed elsewhere")
        val scheduler = Scheduler()
        val blocked = mutableListOf<BrowserConnectionEditor.Block>()
        var saves = 0
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove, readPersisted = { stored.copy() },
            onBlocked = { blocked += it })
        assertEquals(BrowserConnectionEditor.Block.Conflict(BrowserConnectionDraft.Source.LOCAL), editor.checkChanges())
        editor.applyChanges()
        assertEquals(0, saves)
        assertEquals(1, blocked.size)
        stored = initial.copy()
        editor.applyChanges()
        assertEquals(1, saves)
    }

    @Test fun unrelatedExternalGroupChangesDoNotCauseFalseConflict() {
        val initial = draft()
        val current = initial.copy(localSsid = "Edited")
        val stored = initial.copy(externalSsid = "Changed elsewhere")
        val scheduler = Scheduler()
        var saves = 0
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove, readPersisted = { stored.copy() })
        assertNull(editor.checkChanges())
        editor.applyChanges()
        assertEquals(1, saves)
    }

    @Test fun openNetworkRetainsStoredPasswordWithoutCreatingFalseConflictOnNextEdit() {
        val initial = draft()
        val current = initial.copy(localSecurity = ManualHotspotSecurity.OPEN)
        var stored = initial.copy()
        val scheduler = Scheduler()
        var saves = 0
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, { saves++ }, {}, {}, {},
            scheduler::post, scheduler::remove, readPersisted = { stored.copy() },
            saveChanged = { value, _ ->
                saves++
                stored = value.copy(localPassword = if (value.localSecurity == ManualHotspotSecurity.OPEN) stored.localPassword else value.localPassword)
            })
        editor.applyChanges()
        assertEquals(1, saves)
        current.localSsid = "Next name"
        assertNull(editor.checkChanges())
        editor.applyChanges()
        assertEquals(2, saves)
    }

    @Test fun restoredOpenNetworkRetainedPasswordsAreNotUnsavedEdits() {
        val persisted = draft().copy(localSecurity = ManualHotspotSecurity.OPEN, localPassword = "",
            externalSecurity = ManualHotspotSecurity.OPEN, externalPassword = "")
        val current = persisted.copy(localPassword = "retained-local", externalPassword = "retained-lan").apply {
            restoredFromState = true
        }
        val scheduler = Scheduler()
        val blocked = mutableListOf<BrowserConnectionEditor.Block>()
        val editor = BrowserConnectionEditor(current, persisted.copy(), { true }, {}, {}, {}, {},
            scheduler::post, scheduler::remove, readPersisted = { persisted.copy() }, onBlocked = { blocked += it })
        editor.scheduleRestoredEdit()
        assertNull(scheduler.action)
        assertTrue(blocked.isEmpty())
        assertNull(editor.checkChanges())
        current.localSecurity = ManualHotspotSecurity.WPA2
        assertEquals(BrowserConnectionEditor.Block.PasswordReview(BrowserConnectionDraft.Source.LOCAL), editor.checkChanges())
        assertFalse(editor.applyChanges())
        current.localPassword = "reviewed-local"
        editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LOCAL, passwordEdited = true)
        assertNull("after an actual password edit compare to the saved representation", editor.checkChanges())
        assertTrue(editor.applyChanges())
    }

    @Test fun restoredOpenLanNameCanSaveButChangingSecurityRequiresPasswordReview() {
        val persisted = draft().copy(source = BrowserConnectionDraft.Source.LAN,
            externalSecurity = ManualHotspotSecurity.OPEN, externalPassword = "newer-saved-password")
        val current = persisted.copy(externalPassword = "older-restored-password").apply { restoredFromState = true }
        var stored = persisted.copy()
        val scheduler = Scheduler()
        var saves = 0
        val editor = BrowserConnectionEditor(current, persisted.copy(), { true }, {}, {}, {}, {},
            scheduler::post, scheduler::remove, readPersisted = { stored.copy() },
            saveChanged = { value, _ ->
                saves++
                stored = if (value.externalSecurity == ManualHotspotSecurity.OPEN)
                    stored.copy(externalSsid = value.externalSsid)
                else stored.copy(externalSsid = value.externalSsid, externalSecurity = value.externalSecurity,
                    externalPassword = value.externalPassword)
            })
        editor.scheduleRestoredEdit()
        assertNull(scheduler.action)
        current.externalSsid = "Renamed open network"
        editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LAN)
        assertTrue(editor.applyChanges())
        assertEquals("newer-saved-password", stored.externalPassword)
        current.externalSecurity = ManualHotspotSecurity.WPA2
        editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LAN) // Security alone is not password review.
        assertEquals(BrowserConnectionEditor.Block.PasswordReview(BrowserConnectionDraft.Source.LAN), editor.checkChanges())
        assertFalse(editor.applyChanges())
        assertEquals("newer-saved-password", stored.externalPassword)
        current.externalPassword = "user-reviewed-password"
        editor.confirmRestoredEdit(BrowserConnectionDraft.Source.LAN, passwordEdited = true)
        assertTrue(editor.applyChanges())
        assertEquals("user-reviewed-password", stored.externalPassword)
        assertEquals(2, saves)
    }

    @Test fun recoveredSecuredPasswordNeedsReviewEvenWhenOnlyTheNameIsEdited() {
        for (source in BrowserConnectionDraft.Source.entries) {
            for (storedSecurity in listOf(ManualHotspotSecurity.OPEN, ManualHotspotSecurity.WPA2)) {
                var stored = draft().copy(wireless = false)
                when (source) {
                    BrowserConnectionDraft.Source.LOCAL -> {
                        stored.localSecurity = storedSecurity
                        stored.localPassword = "newer-saved-password"
                    }
                    BrowserConnectionDraft.Source.LAN -> {
                        stored.externalSecurity = storedSecurity
                        stored.externalPassword = "newer-saved-password"
                    }
                }
                val current = stored.copy().apply {
                    restoredFromState = true
                    when (source) {
                        BrowserConnectionDraft.Source.LOCAL -> {
                            localSecurity = ManualHotspotSecurity.WPA2
                            localPassword = "older-restored-password"
                        }
                        BrowserConnectionDraft.Source.LAN -> {
                            externalSecurity = ManualHotspotSecurity.WPA2
                            externalPassword = "older-restored-password"
                        }
                    }
                }
                val scheduler = Scheduler()
                var saves = 0
                val editor = BrowserConnectionEditor(current, stored.copy(), { true }, {
                    stored = it.copy()
                    saves++
                }, {}, {}, {}, scheduler::post, scheduler::remove, readPersisted = { stored.copy() })

                when (source) {
                    BrowserConnectionDraft.Source.LOCAL -> current.localSsid = "Reviewed local network"
                    BrowserConnectionDraft.Source.LAN -> current.externalSsid = "Reviewed LAN network"
                }
                editor.confirmRestoredEdit(source) // Editing the name does not confirm the password.
                assertEquals(BrowserConnectionEditor.Block.PasswordReview(source), editor.checkChanges())
                assertFalse(editor.applyChanges())
                assertEquals(0, saves)
                assertEquals("newer-saved-password", when (source) {
                    BrowserConnectionDraft.Source.LOCAL -> stored.localPassword
                    BrowserConnectionDraft.Source.LAN -> stored.externalPassword
                })

                when (source) {
                    BrowserConnectionDraft.Source.LOCAL -> current.localPassword = "user-reviewed-password"
                    BrowserConnectionDraft.Source.LAN -> current.externalPassword = "user-reviewed-password"
                }
                editor.confirmRestoredEdit(source, passwordEdited = true)
                assertTrue(editor.applyChanges())
                assertEquals(1, saves)
                assertEquals("user-reviewed-password", when (source) {
                    BrowserConnectionDraft.Source.LOCAL -> stored.localPassword
                    BrowserConnectionDraft.Source.LAN -> stored.externalPassword
                })
            }
        }
    }

    @Test fun recoveredOpenNameSaveDoesNotAuthorizeAStalePasswordOnLaterSecurityChange() {
        for (source in BrowserConnectionDraft.Source.entries) {
            var stored = draft().copy(wireless = false)
            when (source) {
                BrowserConnectionDraft.Source.LOCAL -> stored.localPassword = "newer-saved-password"
                BrowserConnectionDraft.Source.LAN -> stored.externalPassword = "newer-saved-password"
            }
            val current = stored.copy().apply {
                restoredFromState = true
                when (source) {
                    BrowserConnectionDraft.Source.LOCAL -> {
                        localSecurity = ManualHotspotSecurity.OPEN
                        localPassword = "older-restored-password"
                        localSsid = "Renamed local network"
                    }
                    BrowserConnectionDraft.Source.LAN -> {
                        externalSecurity = ManualHotspotSecurity.OPEN
                        externalPassword = "older-restored-password"
                        externalSsid = "Renamed LAN network"
                    }
                }
            }
            val scheduler = Scheduler()
            val editor = BrowserConnectionEditor(current, stored.copy(), { true }, {}, {}, {}, {},
                scheduler::post, scheduler::remove, readPersisted = { stored.copy() },
                saveChanged = { value, _ ->
                    stored = when (source) {
                        BrowserConnectionDraft.Source.LOCAL -> stored.copy(localSsid = value.localSsid,
                            localSecurity = value.localSecurity,
                            localPassword = if (value.localSecurity == ManualHotspotSecurity.OPEN)
                                stored.localPassword else value.localPassword)
                        BrowserConnectionDraft.Source.LAN -> stored.copy(externalSsid = value.externalSsid,
                            externalSecurity = value.externalSecurity,
                            externalPassword = if (value.externalSecurity == ManualHotspotSecurity.OPEN)
                                stored.externalPassword else value.externalPassword)
                    }
                })

            editor.confirmRestoredEdit(source) // An OPEN name change leaves the stored password alone.
            assertTrue(editor.applyChanges())
            assertEquals("newer-saved-password", when (source) {
                BrowserConnectionDraft.Source.LOCAL -> stored.localPassword
                BrowserConnectionDraft.Source.LAN -> stored.externalPassword
            })
            when (source) {
                BrowserConnectionDraft.Source.LOCAL -> current.localSecurity = ManualHotspotSecurity.WPA2
                BrowserConnectionDraft.Source.LAN -> current.externalSecurity = ManualHotspotSecurity.WPA2
            }
            editor.confirmRestoredEdit(source) // Changing security alone does not review the password.
            assertEquals(BrowserConnectionEditor.Block.PasswordReview(source), editor.checkChanges())
            assertFalse(editor.applyChanges())
            assertEquals("newer-saved-password", when (source) {
                BrowserConnectionDraft.Source.LOCAL -> stored.localPassword
                BrowserConnectionDraft.Source.LAN -> stored.externalPassword
            })
        }
    }

    @Test fun editingOpenNetworkNameKeepsPersistedPasswordAsConflictBaseline() {
        val initial = draft().copy(localSecurity = ManualHotspotSecurity.OPEN, localPassword = "retained-local")
        val current = initial.copy(localSsid = "First name")
        var stored = initial.copy()
        val scheduler = Scheduler()
        var saves = 0
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, {}, {}, {}, {},
            scheduler::post, scheduler::remove, readPersisted = { stored.copy() },
            saveChanged = { value, _ ->
                saves++
                stored = stored.copy(localSsid = value.localSsid) // OPEN -> OPEN keeps the stored password.
            })
        assertTrue(editor.applyChanges())
        assertEquals(1, saves)
        current.localSsid = "Second name"
        assertNull(editor.checkChanges())
        assertTrue(editor.applyChanges())
        assertEquals("retained-local", stored.localPassword)
        assertEquals(2, saves)
    }

    @Test fun saveFailureDoesNotAdvanceBaselineOrReportSuccess() {
        val initial = draft()
        val current = initial.copy(localSsid = "Pending")
        val scheduler = Scheduler()
        var attempts = 0
        var committed = 0
        val editor = BrowserConnectionEditor(current, initial.copy(), { true }, { }, { committed++ }, {}, {},
            scheduler::post, scheduler::remove, saveChanged = { _, _ ->
                attempts++
                if (attempts == 1) throw IllegalStateException("synthetic failure")
            })
        try {
            editor.applyChanges()
            fail("save error must propagate")
        } catch (_: IllegalStateException) { }
        assertEquals(0, committed)
        editor.applyChanges()
        assertEquals(2, attempts)
        assertEquals(1, committed)
    }

}
