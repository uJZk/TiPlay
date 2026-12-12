package com.shilapi.xcertplay

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.DigitsKeyListener
import android.text.style.RelativeSizeSpan
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.HotspotAddressVpn
import com.shilapi.xcertplay.network.HotspotAddresses
import com.shilapi.xcertplay.network.HotspotExtraAddress
import com.shilapi.xcertplay.network.HotspotExtraAddressKeeper
import com.shilapi.xcertplay.network.ShizukuSystem
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * The hotspot address rows of the Tesla browser card (phone + browser mode only): the hotspot's current IPv4, the
 * "Hotspot address · Method" chooser, the address row, and what the chosen method is doing.
 *
 * Building the search index ([indexing]) adds the two rows and nothing else: no hotspot probe, no `su`, no Shizuku, no
 * VpnService. The first root prompt, the Shizuku permission request and the VPN consent come only from a tap here.
 * Every method applies at once, so nothing here marks a reconnect.
 */
internal class HotspotExtraAddressCard(
    private val activity: Activity,
    private val indexing: Boolean,
    private val colors: Colors,
    /** A 14 sp note in the muted colour, not yet added to a parent. */
    private val note: (String) -> TextView,
    /** A "Title · Value" setting row, added to the parent. */
    private val settingRow: (parent: LinearLayout, text: String, click: () -> Unit) -> Unit,
    /** A plain action button, added to the parent and returned. */
    private val actionButton: (parent: LinearLayout, text: String, click: () -> Unit) -> Button,
    private val rerender: () -> Unit,
    private val showEndpoint: Boolean = true,
    private val hintReporter: ((String, String?) -> Unit)? = null,
    private val showOperationalHints: () -> Boolean = { true },
    private val browserConnected: () -> Boolean = { false },
    private val operationFeedback: HotspotOperationFeedback? = null,
    private val methodPicker: A2uiHotspotMethodView? = null,
    private val isCurrentPage: () -> Boolean = { true },
) {
    data class Colors(val muted: Int, val warning: Int, val ready: Int)

    private val app = activity.applicationContext
    private var operation: HotspotOperationFeedback.Operation? = null
    private var probeToken: LatestSettingsProbe.Token? = null
    fun disposeAuthorizationObservation() { operationFeedback?.disposePage() }

    fun build(parent: LinearLayout) {
        val method = HotspotExtraAddressSettings.method(app)
        if (methodPicker != null) {
            operationFeedback?.attachPage(activity, isCurrentPage)
            operationFeedback?.cancelAuthorizationUnless(method)
        }
        val address = HotspotExtraAddressSettings.address(app)
        val text = address.hostAddress.orEmpty()
        val current = note(activity.getString(R.string.settings_hotspot_address_checking)).apply {
            visibility = if (method == HotspotAddressMethod.NORMAL) View.VISIBLE else View.GONE
            TiPlayNativeUi(activity).emphasize(this)
        }
        val blocked = note(activity.getString(R.string.settings_hotspot_address_blocked)).apply {
            setTextColor(colors.warning)
            visibility = View.GONE
        }
        if (methodPicker == null)
            settingRow(parent, "${activity.getString(R.string.settings_browser_hotspot_address_repair)} · ${label(method)}", ::chooseMethod)
        val methodResult = if (operationFeedback != null && methodPicker == null) note("").apply {
            visibility = View.GONE
            tag = "hotspot_operation_result"
            parent.addView(this)
        } else null
        if (showEndpoint) {
            if (method != HotspotAddressMethod.NORMAL) {
                settingRow(parent, "${activity.getString(R.string.settings_browser_hotspot_address)} · " +
                    "$text:${BrowserEndpointSettings.port(app)}", ::editAddress)
            } else parent.addView(current)
        }
        if (method == HotspotAddressMethod.NORMAL) parent.addView(blocked)
        if (indexing) return
        val status = note("").also(parent::addView)
        // Keep the probe anchor attached for repaired addresses too, without a duplicate address line.
        if (!showEndpoint || method != HotspotAddressMethod.NORMAL) parent.addView(current.apply { visibility = View.GONE })
        fun checkAuthorizationRevoked(result: HotspotOperationFeedback.Operation?) {
            Thread({
                val revoked = runCatching { ShizukuSystem.running() && !ShizukuSystem.permissionGranted() }.getOrDefault(false)
                activity.runOnUiThread {
                    if (revoked && isCurrentPage() && status.isAttachedToWindow && result?.isCurrent() == true &&
                        HotspotExtraAddressSettings.method(app) == method &&
                        operationFeedback?.authorizationSucceeded(method) == true) clearOperation()
                }
            }, "tiplay-authorization-revocation-check").start()
        }
        fun authorize() {
            operation = operationFeedback?.begin(HotspotOperationFeedback.Target.AUTHORIZATION, method)
            val result = operation
            when (method) {
                HotspotAddressMethod.SHIZUKU -> if (methodPicker == null) allowShizuku()
                    else operationFeedback?.startShizukuAuthorization(result)
                HotspotAddressMethod.VPN -> if (methodPicker == null) allowVpn()
                    else operationFeedback?.startVpnAuthorization(result)
                else -> Unit
            }
        }
        val actionLabel = when (method) {
            HotspotAddressMethod.SHIZUKU -> R.string.settings_hotspot_shizuku_allow
            HotspotAddressMethod.VPN -> R.string.settings_hotspot_vpn_allow
            else -> null
        }
        val phoneAction = if (methodPicker != null && actionLabel != null) {
            A2uiHotspotAuthorizationView(activity, method, actionLabel,
                canInvoke = { isCurrentPage() && HotspotExtraAddressSettings.method(app) == method && showOperationalHints() },
                onAction = ::authorize,
                onDismiss = { _, lease ->
                    val result = lease as? HotspotOperationFeedback.Operation
                    if (result != null && result.isCurrent() && result === operationFeedback?.currentAuthorization(method) &&
                        isCurrentPage() && HotspotExtraAddressSettings.method(app) == method)
                        operationFeedback?.cancelAuthorization()
                }).also { parent.addView(it.view, LinearLayout.LayoutParams(-1, -2)) }
        } else null
        val action: View? = when {
            phoneAction != null -> phoneAction.view
            actionLabel != null -> actionButton(parent, activity.getString(actionLabel), ::authorize)
            else -> null
        }
        val actionResult = if (operationFeedback != null && action != null && phoneAction == null) note("").apply {
            visibility = View.GONE
            tag = "hotspot_authorization_result"
            parent.addView(this)
        } else null
        val refresh = {
            showStatus(method, status, action, phoneAction)
            if (phoneAction != null && method == HotspotAddressMethod.SHIZUKU)
                operationFeedback?.reconcileShizukuAvailability(HotspotExtraAddressKeeper.state)
        }
        operationFeedback?.bind(methodResult, actionResult, phoneAction?.let { control ->
            { message ->
                control.showFeedback(message.takeIf { operationFeedback?.owns(method) == true },
                    operationFeedback?.currentAuthorization(method))
                refresh()
            }
        })
        refresh()
        val keeperListener: (HotspotExtraAddressKeeper.State) -> Unit = {
            activity.runOnUiThread {
                if (status.isAttachedToWindow) {
                    if (phoneAction != null && operationFeedback?.authorizationSucceeded(method) == true &&
                        method == HotspotAddressMethod.SHIZUKU &&
                        HotspotExtraAddressKeeper.state == HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded)
                        checkAuthorizationRevoked(operationFeedback?.currentAuthorization(method))
                    if (!rootCheckInProgress.get() &&
                        !(phoneAction != null && operationFeedback?.ownsAuthorization(method) == true)) clearOperation()
                    refresh()
                    probe(current, blocked, method) // the address list changes with it
                }
            }
        }
        val vpnListener: (HotspotAddressVpn.State) -> Unit = {
            activity.runOnUiThread { if (status.isAttachedToWindow) {
                if (!rootCheckInProgress.get() &&
                    !(phoneAction != null && operationFeedback?.ownsAuthorization(method) == true)) clearOperation()
                refresh()
            } }
        }
        // Only while the rows are on screen; a new render replaces them.
        val attachment = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                HotspotExtraAddressKeeper.addListener(keeperListener)
                HotspotAddressVpn.addListener(vpnListener)
                refresh() // it may have changed since build()
                probe(current, blocked, method)
            }
            override fun onViewDetachedFromWindow(view: View) {
                probes.cancel(probeToken)
                probeToken = null
                HotspotExtraAddressKeeper.removeListener(keeperListener)
                HotspotAddressVpn.removeListener(vpnListener)
            }
        }
        status.addOnAttachStateChangeListener(attachment)
        // A refresh may build these rows inside a parent that is already on screen.
        if (status.isAttachedToWindow) attachment.onViewAttachedToWindow(status)
    }

    private fun clearOperation() {
        operationFeedback?.cancel()
    }

    /** This line is reserved for the result of this card's explicit button operation. */
    private fun showOperation(message: Int, result: HotspotOperationFeedback.Operation? = operation) {
        if (hintReporter == null) Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        else {
            result?.show(message)
        }
    }

    /** The chooser's label. */
    private fun label(method: HotspotAddressMethod): String = activity.getString(method.label)

    private fun chooserItem(method: HotspotAddressMethod): CharSequence {
        val title = label(method)
        val hint = activity.getString(when (method) {
            HotspotAddressMethod.NORMAL -> R.string.settings_hotspot_method_normal_description
            HotspotAddressMethod.ROOT -> R.string.settings_hotspot_method_root_description
            HotspotAddressMethod.SHIZUKU -> R.string.settings_hotspot_method_shizuku_description
            HotspotAddressMethod.VPN -> R.string.settings_hotspot_method_vpn_description
        }, HotspotExtraAddressSettings.address(app).hostAddress.orEmpty())
        return SpannableStringBuilder(title).append('\n').append(hint).apply {
            setSpan(RelativeSizeSpan(0.8f), length - hint.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun probe(current: TextView, blocked: TextView, method: HotspotAddressMethod) {
        val context = app // The worker must not retain this card or its activity.
        probeToken = probes.request(
            work = { runCatching { HotspotAddresses.current(context) }.getOrNull() },
            deliver = { hotspot ->
                if (current.isAttachedToWindow) showHotspot(current, blocked, hotspot, method)
            },
        )
    }

    private fun showHotspot(current: TextView, blocked: TextView, hotspot: HotspotAddresses.Current?,
        method: HotspotAddressMethod) {
        if (hintReporter != null) {
            current.visibility = View.GONE
            blocked.visibility = View.GONE
            val relevant = showOperationalHints() && method == HotspotAddressMethod.NORMAL && !browserConnected()
            // Unknown/off switch state already has one precise instruction in the main network observation.
            val knownOn = com.shilapi.xcertplay.network.CarHotspotStatus.isEnabled(activity) == true
            val addresses = hotspot?.ipv4.orEmpty()
            hintReporter.invoke("address", if (relevant && knownOn && addresses.isEmpty())
                activity.getString(R.string.settings_hint_address_unknown) else null)
            hintReporter.invoke("reachability", if (relevant && addresses.isNotEmpty() && addresses.none(HotspotExtraAddress::isAllowed))
                activity.getString(R.string.settings_hint_address_blocked) else null)
            return
        }
        if (hotspot == null || hotspot.ipv4.isEmpty()) {
            if (!showEndpoint && method == HotspotAddressMethod.NORMAL) current.visibility = View.VISIBLE
            current.text = activity.getString(R.string.settings_hotspot_not_found)
            current.setTextColor(colors.warning)
            blocked.visibility = View.GONE
            return
        }
        if (!showEndpoint) current.visibility = View.GONE
        current.text = if (AirPlayPersistence.isPhoneBrowserMode(activity)) {
            activity.getString(R.string.settings_browser_hotspot_endpoint,
                hotspot.ipv4.joinToString(", ") { "${it.hostAddress.orEmpty()}:${BrowserEndpointSettings.port(app)}" })
        } else activity.getString(R.string.settings_hotspot_current_address,
            hotspot.ipv4.joinToString(", ") { it.hostAddress.orEmpty() })
        current.setTextColor(colors.muted)
        // With another method, its status line says what happens instead.
        blocked.visibility = if (method == HotspotAddressMethod.NORMAL &&
            hotspot.ipv4.none(HotspotExtraAddress::isAllowed)) View.VISIBLE else View.GONE
    }

    private fun showStatus(method: HotspotAddressMethod, line: TextView, action: View?, phoneAction: A2uiHotspotAuthorizationView?) {
        var showAction = false
        val (text, color) = when {
            rootCheckInProgress.get() && hintReporter == null -> activity.getString(R.string.settings_hotspot_extra_address_root_checking) to colors.muted
            method == HotspotAddressMethod.NORMAL -> null to colors.muted
            !HotspotExtraAddressSettings.manualHotspotLink(app) -> activity.getString(
                R.string.settings_hotspot_extra_address_manual_only,
                activity.getString(R.string.built_in_car_hotspot)) to colors.warning
            method == HotspotAddressMethod.VPN -> vpnStatus().also {
                showAction = HotspotAddressVpn.state == HotspotAddressVpn.State.NeedsConsent ||
                    HotspotAddressVpn.state == HotspotAddressVpn.State.Revoked
            }
            !HotspotExtraAddressKeeper.running -> activity.getString(R.string.settings_hotspot_extra_address_paused) to colors.muted
            else -> keeperStatus(HotspotExtraAddressKeeper.state).also {
                showAction = HotspotExtraAddressKeeper.state == HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded
            }
        }
        line.text = text.orEmpty()
        line.setTextColor(color)
        if (hintReporter != null) {
            val healthy = (method == HotspotAddressMethod.VPN && HotspotAddressVpn.state == HotspotAddressVpn.State.Up) ||
                (method != HotspotAddressMethod.VPN && HotspotExtraAddressKeeper.state is HotspotExtraAddressKeeper.State.Added)
            val waitingForHotspot = method != HotspotAddressMethod.VPN && HotspotExtraAddressKeeper.state == HotspotExtraAddressKeeper.State.NoHotspot
            val message = when {
                method == HotspotAddressMethod.VPN && HotspotAddressVpn.state is HotspotAddressVpn.State.Failed -> activity.getString(R.string.settings_hint_vpn_failed)
                method == HotspotAddressMethod.SHIZUKU && HotspotExtraAddressKeeper.state == HotspotExtraAddressKeeper.State.ShizukuUnavailable -> activity.getString(R.string.settings_hint_shizuku_start)
                method != HotspotAddressMethod.VPN && !HotspotExtraAddressKeeper.running && !rootCheckInProgress.get() -> null
                else -> text
            }
            val runningFailure = operationFeedback?.hasIndependentRuntimeFailure(method) == true
            hintReporter.invoke("method", message.takeIf {
                showOperationalHints() && !healthy && !waitingForHotspot &&
                    (operationFeedback?.owns(method) != true || runningFailure)
            })
            line.visibility = View.GONE
        } else line.visibility = if (text == null) View.GONE else View.VISIBLE
        val showHint = hintReporter == null || showOperationalHints()
        val keepFeedback = phoneAction != null && operationFeedback?.ownsAuthorization(method) == true &&
            operationFeedback.hasMessage
        phoneAction?.setEnabled(showAction && showHint &&
            (method == HotspotAddressMethod.VPN || operationFeedback?.authorizationSucceeded(method) != true) &&
            operationFeedback?.authorizationPending(method) != true)
        action?.visibility = if ((showAction || keepFeedback) && showHint) View.VISIBLE else View.GONE
    }

    private fun keeperStatus(state: HotspotExtraAddressKeeper.State): Pair<String, Int> = when (state) {
        HotspotExtraAddressKeeper.State.Off -> activity.getString(R.string.settings_hotspot_address_checking) to colors.muted
        HotspotExtraAddressKeeper.State.NoHotspot ->
            activity.getString(R.string.settings_hotspot_extra_address_waiting) to colors.muted
        is HotspotExtraAddressKeeper.State.Added ->
            activity.getString(R.string.settings_hotspot_extra_address_added, state.iface) to colors.ready
        HotspotExtraAddressKeeper.State.RootDenied ->
            activity.getString(R.string.settings_hotspot_extra_address_no_root) to colors.warning
        HotspotExtraAddressKeeper.State.Blocked ->
            activity.getString(R.string.settings_hotspot_shizuku_blocked) to colors.warning
        HotspotExtraAddressKeeper.State.ShizukuUnavailable ->
            activity.getString(R.string.settings_hotspot_shizuku_not_running) to colors.warning
        HotspotExtraAddressKeeper.State.ShizukuPermissionNeeded ->
            activity.getString(R.string.settings_hotspot_shizuku_permission) to colors.warning
        is HotspotExtraAddressKeeper.State.Failed ->
            activity.getString(R.string.settings_hotspot_extra_address_failed) to colors.warning
    }

    private fun vpnStatus(): Pair<String, Int> = when (HotspotAddressVpn.state) {
        HotspotAddressVpn.State.Up -> activity.getString(R.string.settings_hotspot_vpn_up,
            HotspotExtraAddressSettings.address(app).hostAddress.orEmpty()) to colors.ready
        HotspotAddressVpn.State.Starting -> activity.getString(R.string.settings_hotspot_vpn_starting) to colors.muted
        HotspotAddressVpn.State.NeedsConsent -> activity.getString(R.string.settings_hotspot_vpn_consent) to colors.warning
        HotspotAddressVpn.State.OtherVpn -> activity.getString(R.string.settings_hotspot_vpn_other) to colors.warning
        HotspotAddressVpn.State.WiredCarPlayVpn -> activity.getString(R.string.settings_hotspot_vpn_wired) to colors.warning
        HotspotAddressVpn.State.Revoked -> activity.getString(R.string.settings_hotspot_vpn_revoked) to colors.warning
        is HotspotAddressVpn.State.Failed -> activity.getString(R.string.settings_hotspot_vpn_failed) to colors.warning
        HotspotAddressVpn.State.Off -> activity.getString(R.string.settings_hotspot_extra_address_paused) to colors.muted
    }

    private fun chooseMethod() {
        if (rootCheckInProgress.get()) return
        val methods = HotspotAddressMethod.entries
        val saved = HotspotExtraAddressSettings.method(app)
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = TiPlayNativeUi(activity).dp(24)
            setPadding(padding, padding / 2, padding, 0)
            addView(TiPlayNativeUi(activity).label(activity.getString(R.string.settings_browser_hotspot_address_repair), heading = true))
            addView(note(activity.getString(R.string.settings_browser_hotspot_address_explanation)))
        }
        val dialog = AlertDialog.Builder(activity)
            .setCustomTitle(body)
            .setSingleChoiceItems(methods.map(::chooserItem).toTypedArray(), methods.indexOf(saved)) { dialog, index ->
                dialog.dismiss()
                choose(methods[index], saved)
            }.setNegativeButton(R.string.cancel, null).create()
        TiPlayNativeUi(activity).showDialog(dialog)
    }

    /**
     * Choosing a method again retries its permission step (root, Shizuku, VPN consent) and what stopped it (a ROM that
     * blocked Shizuku, a revoked VPN).
     */
    internal fun chooseFromPicker(next: HotspotAddressMethod, result: (HotspotAddressMethod, Int, Boolean) -> Unit,
        currentChoice: () -> Boolean) {
        // Match the inherited chooser: a root request already in progress blocks another method choice.
        if (rootCheckInProgress.get()) {
            result(HotspotExtraAddressSettings.method(app), R.string.settings_hotspot_extra_address_root_checking, true)
            return
        }
        choose(next, HotspotExtraAddressSettings.method(app), result, currentChoice)
    }

    private fun choose(next: HotspotAddressMethod, previous: HotspotAddressMethod,
        pickerResult: ((HotspotAddressMethod, Int, Boolean) -> Unit)? = null,
        currentChoice: (() -> Boolean)? = null) {
        operation = operationFeedback?.begin(HotspotOperationFeedback.Target.METHOD, next)
        if (next == HotspotAddressMethod.ROOT) return checkRootThenApply(previous, pickerResult)
        val leftShizuku = try {
            apply(next, previous, retry = true, picker = pickerResult != null)
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (pickerResult == null) throw failure
            val saved = HotspotExtraAddressSettings.method(app)
            if (previous == HotspotAddressMethod.SHIZUKU && saved == next &&
                next != HotspotAddressMethod.SHIZUKU && next != HotspotAddressMethod.ROOT)
                pickerResult(saved, R.string.settings_hotspot_shizuku_left, false)
            pickerResult(saved, R.string.settings_hotspot_method_failed, true)
            return
        }
        pickerResult?.invoke(next, if (leftShizuku) R.string.settings_hotspot_shizuku_left else R.string.settings_hotspot_method_selected, true)
        when (next) {
            HotspotAddressMethod.VPN -> if (HotspotAddressVpn.state == HotspotAddressVpn.State.NeedsConsent) {
                var handoff: String? = null
                openVpnConsent(
                    onBeforeLaunch = if (pickerResult == null) null else { { handoff = methodPicker?.prepareSystemHandoff() } },
                    onFailure = if (pickerResult == null) null else { {
                        methodPicker?.cancelSystemHandoff(handoff)
                        pickerResult(next, R.string.settings_hotspot_vpn_no_consent_screen, true)
                    } },
                )
            }
            HotspotAddressMethod.SHIZUKU -> {
                val handoff = if (pickerResult == null) null else methodPicker?.prepareSystemHandoff()
                requestShizukuIfNeeded(quiet = true,
                    shouldPrompt = if (currentChoice == null) null else {
                        { currentChoice() && HotspotExtraAddressSettings.method(app) == HotspotAddressMethod.SHIZUKU }
                    },
                    onNoPrompt = if (pickerResult == null) null else { { methodPicker?.cancelSystemHandoff(handoff) } },
                    onFailure = if (pickerResult == null) null else { message ->
                        if (HotspotExtraAddressSettings.method(app) == next) pickerResult(next, message, true)
                    })
            }
            else -> Unit
        }
    }

    private fun apply(next: HotspotAddressMethod, previous: HotspotAddressMethod, retry: Boolean = false, picker: Boolean = false): Boolean {
        HotspotExtraAddressSettings.saveMethod(app, next)
        HotspotExtraAddressSettings.sync(app, retry) // starts the new method, cleans up the old one
        // Root takes the address over (and removes it when the driver leaves Root), so only the others leave it behind.
        val leftShizuku = previous == HotspotAddressMethod.SHIZUKU && next != HotspotAddressMethod.SHIZUKU && next != HotspotAddressMethod.ROOT
        if (leftShizuku && !picker) Toast.makeText(activity, R.string.settings_hotspot_shizuku_left, Toast.LENGTH_LONG).show()
        rerender()
        return leftShizuku
    }

    private fun checkRootThenApply(previous: HotspotAddressMethod, pickerResult: ((HotspotAddressMethod, Int, Boolean) -> Unit)? = null) {
        if (!rootCheckInProgress.compareAndSet(false, true)) {
            pickerResult?.invoke(HotspotExtraAddressSettings.method(app), R.string.settings_hotspot_extra_address_root_checking, true)
            return
        }
        if (pickerResult == null) {
            if (hintReporter != null) showOperation(R.string.settings_hotspot_extra_address_root_checking) else rerender()
        } else pickerResult(HotspotExtraAddressSettings.method(app), R.string.settings_hotspot_extra_address_root_checking, false)
        val handoff = if (pickerResult == null) null else methodPicker?.prepareSystemHandoff()
        val result = operation
        // The first su call: the root manager may show its prompt, so it waits off the main thread.
        Thread({
            val granted = try {
                runCatching { HotspotExtraAddressKeeper.checkRoot() }.getOrDefault(false)
            } finally {
                rootCheckInProgress.set(false)
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) {
                    if (granted) {
                        HotspotExtraAddressSettings.saveMethod(app, HotspotAddressMethod.ROOT)
                        HotspotExtraAddressSettings.sync(app, retry = true)
                    }
                    return@runOnUiThread
                }
                if (granted) {
                    try {
                        clearOperation()
                        apply(HotspotAddressMethod.ROOT, previous, retry = true, picker = pickerResult != null)
                        pickerResult?.invoke(HotspotAddressMethod.ROOT, R.string.settings_hotspot_method_selected, true)
                    } catch (cancelled: java.util.concurrent.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (pickerResult == null) throw failure
                        pickerResult(HotspotExtraAddressSettings.method(app), R.string.settings_hotspot_method_failed, true)
                    }
                } else {
                    if (pickerResult != null) pickerResult(HotspotExtraAddressSettings.method(app), R.string.settings_hotspot_extra_address_root_refused, true)
                    else if (hintReporter != null) showOperation(R.string.settings_hotspot_extra_address_root_refused, result)
                    else {
                        Toast.makeText(activity, R.string.settings_hotspot_extra_address_root_refused, Toast.LENGTH_LONG).show()
                        rerender()
                    }
                }
                methodPicker?.completeSystemHandoff(handoff)
            }
        }, "tiplay-root-check").start()
    }

    /** The "Allow the VPN" button: checks again (another VPN, consent, a revoke), then asks Android if it must. */
    private fun allowVpn() {
        HotspotExtraAddressSettings.sync(app, retry = true)
        if (HotspotAddressVpn.state == HotspotAddressVpn.State.NeedsConsent) openVpnConsent()
    }

    /**
     * Opens Android's VPN consent. Only after a sync found no other VPN and no wired CarPlay VPN, which the consent
     * would switch off.
     */
    private fun openVpnConsent(onFailure: (() -> Unit)? = null, onBeforeLaunch: (() -> Unit)? = null) {
        val consent = HotspotAddressVpn.consentIntent(activity)
        if (consent == null) {
            HotspotExtraAddressSettings.sync(app)
            return
        }
        // Android identifies the requesting package through the result recipient.
        // The dialog records consent; the host resumes and starts the tunnel.
        try {
            onBeforeLaunch?.invoke()
            activity.startActivityForResult(consent, VPN_CONSENT_REQUEST)
        } catch (_: ActivityNotFoundException) {
            if (onFailure != null) onFailure() else showOperation(R.string.settings_hotspot_vpn_no_consent_screen)
        } catch (failure: SecurityException) {
            if (onFailure != null) onFailure() else throw failure
        }
    }

    private fun allowShizuku() = requestShizukuIfNeeded(quiet = false)

    /** Shizuku's own dialog, from a tap. Its answer reaches the keeper, which adds the address. */
    private fun requestShizukuIfNeeded(quiet: Boolean, onFailure: ((Int) -> Unit)? = null,
        onNoPrompt: (() -> Unit)? = null, shouldPrompt: (() -> Boolean)? = null) {
        val result = operation
        Thread({
            val running = runCatching { ShizukuSystem.running() }.getOrDefault(false)
            val granted = running && runCatching { ShizukuSystem.permissionGranted() }.getOrDefault(false)
            var prompted = false
            var stale = false
            val message = when {
                !running -> R.string.settings_hotspot_shizuku_not_running.takeUnless { quiet }
                granted -> null
                ShizukuSystem.permissionDeniedForGood() -> R.string.settings_hotspot_shizuku_denied
                else -> {
                    if (shouldPrompt != null && !shouldPrompt()) {
                        stale = true
                        null
                    } else {
                        prompted = ShizukuSystem.requestPermission()
                        if (prompted) null else R.string.settings_hotspot_shizuku_denied
                    }
                }
            }
            if (!prompted && onNoPrompt != null) activity.runOnUiThread { onNoPrompt() }
            if (stale) return@Thread
            if (message == null) HotspotExtraAddressKeeper.checkNow()
            else activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    if (onFailure != null) onFailure(message) else showOperation(message, result)
                }
            }
        }, "tiplay-shizuku-permission").start()
    }

    internal fun editAddress() {
        val method = HotspotExtraAddressSettings.method(app)
        val vpn = method == HotspotAddressMethod.VPN
        val errorMessage = if (vpn) R.string.settings_browser_vpn_endpoint_invalid else R.string.settings_browser_endpoint_invalid
        val saved = HotspotExtraAddressSettings.address(app)
        val savedPort = BrowserEndpointSettings.port(app)
        val input = EditText(activity).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            keyListener = DigitsKeyListener.getInstance("0123456789.:")
            setText("${saved.hostAddress}:$savedPort")
            TiPlayNativeUi(activity).emphasize(this)
            hint = "${HotspotExtraAddress.DEFAULT}:$savedPort"
        }
        val padding = (24 * activity.resources.displayMetrics.density).roundToInt()
        val body = FrameLayout(activity).apply {
            setPadding(padding, padding / 3, padding, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.settings_hotspot_extra_address_value)
            .setMessage(if (vpn) R.string.settings_browser_vpn_endpoint_hint else R.string.settings_browser_endpoint_hint)
            .setView(body)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                // Resolve again on Save in case an external settings update changed the selected repair method.
                val currentMethod = HotspotExtraAddressSettings.method(app)
                val endpoint = BrowserEndpointSettings.parse(input.text.toString(), savedPort, currentMethod)
                if (endpoint == null) {
                    input.error = activity.getString(if (currentMethod == HotspotAddressMethod.VPN)
                        R.string.settings_browser_vpn_endpoint_invalid else R.string.settings_browser_endpoint_invalid)
                    return@setOnClickListener
                }
                dialog.dismiss()
                if (endpoint.address != saved) {
                    HotspotExtraAddressSettings.saveAddress(app, endpoint.address)
                }
                val portChanged = BrowserEndpointSettings.savePort(app, endpoint.port)
                if (endpoint.address != saved) HotspotExtraAddressSettings.sync(app)
                if (portChanged) TeslaBrowserLink.onPortChanged()
                rerender()
            }
        }
        dialog.show()
        if (BrowserEndpointSettings.parse(input.text.toString(), savedPort, method) == null) {
            input.error = activity.getString(errorMessage)
        }
    }

    companion object {
        private const val VPN_CONSENT_REQUEST = 0x4856
        private val probes = LatestSettingsProbe<HotspotAddresses.Current?>("tiplay-hotspot-probe")

        internal fun awaitProbesForTest(): Boolean = probes.awaitIdle()

        /** Process-wide, so a render during the check keeps the chooser busy. */
        internal val rootCheckInProgress = AtomicBoolean(false)
    }
}
