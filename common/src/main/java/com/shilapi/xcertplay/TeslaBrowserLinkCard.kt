package com.shilapi.xcertplay

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.network.HotspotAddressVpn
import com.shilapi.xcertplay.network.HotspotAddresses
import com.shilapi.xcertplay.network.HotspotExtraAddressKeeper
import kotlin.math.roundToInt

/**
 * The browser link rows of the Tesla browser card (phone + browser mode only, integration E4): what the link is doing,
 * the local network permission (Android 17), the pairing code, and the HTTPS page link with its Copy button.
 *
 * Building the search index ([indexing]) adds the row titles only: it starts no server, creates no pairing code and
 * reads no network interface. Otherwise the links probe the hotspot's address, on a thread.
 */
internal class TeslaBrowserLinkCard(
    private val activity: Activity,
    private val indexing: Boolean,
    private val colors: HotspotExtraAddressCard.Colors,
    /** A 14 sp note in the muted colour, not yet added to a parent. */
    private val note: (String) -> TextView,
    /** A "Title · Value" setting row, added to the parent. */
    private val settingRow: (parent: LinearLayout, text: String, click: () -> Unit) -> Unit,
    /** A plain button, added to the parent. */
    private val actionRow: (parent: LinearLayout, text: String, click: () -> Unit) -> Unit,
    private val requestLocalNetwork: () -> Unit,
    private val rerender: () -> Unit,
    private val compactEndpoint: Boolean = false,
    private val hintReporter: ((String, String?) -> Unit)? = null,
    private val hotspotReader: (Context) -> HotspotAddresses.Current? = HotspotAddresses::current,
    private val openSystemSettings: (Intent) -> Unit = activity::startActivity,
    private val clipboardAccess: () -> ClipboardManager? = { activity.getSystemService(ClipboardManager::class.java) },
    private val writeClipboard: (ClipboardManager, ClipData) -> Unit = { clipboard, clip -> clipboard.setPrimaryClip(clip) },
    private val pairingControl: A2uiBrowserPairingView? = null,
    private val endpointControl: A2uiHotspotEndpointEditor? = null,
    private val localNetworkControl: BrowserLocalNetworkPermission? = null,
) {
    private val app = activity.applicationContext
    private var probeToken: LatestSettingsProbe.Token? = null

    fun build(parent: LinearLayout) {
        val status = note("")
        showState(status, TeslaBrowserLink.state)
        // The index needs the title only; a first build of the card creates the code, which needs no network.
        val code = if (indexing) "" else TeslaBrowserLink.pairingCode(app)
        if (indexing) {
            settingRow(parent, activity.getString(R.string.settings_browser_pairing_code)) { }
            return
        }

        if (hintReporter == null) parent.addView(note(activity.getString(R.string.settings_browser_link_car)).withTopPadding())
        val pageAddress = TeslaBrowserLink.pageAddress(app).removeSuffix("/")
        fun connectionLink(hotspot: String?): String = TeslaBrowserPageLinks.pageLink(
            TeslaBrowserLink.pageAddress(app), code,
            TeslaBrowserLink.browserAddress(app, hotspot) ?: TeslaBrowserPageLinks.PAGE_DEFAULT_PHONE_ADDRESS,
            BrowserEndpointSettings.port(app), explicitEndpoint = true)
        var copyPageLink = connectionLink(null)
        if (hintReporter != null) {
            val pageText = A2uiBrowserSelectableText(activity, "browser-page-address", pageAddress)
            parent.addView(pageText.view, LinearLayout.LayoutParams(-1, -2))
        } else {
            parent.addView(linkText(pageAddress))
        }
        if (hintReporter != null) {
            val copyAction = A2uiBrowserCopyActionView(activity, onCopy = { copy(copyPageLink, showLegacyToast = false) },
                systemConfirmsCopy = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            parent.addView(copyAction.view, LinearLayout.LayoutParams(-1, -2))
        } else {
            // Keep the upstream card's existing native path.
            actionRow(parent, activity.getString(R.string.settings_browser_link_copy)) { copy(copyPageLink) }
        }
        if (pairingControl != null) {
            parent.addView(pairingControl.row(code), LinearLayout.LayoutParams(-1, -2))
        } else {
            settingRow(parent, "${activity.getString(R.string.settings_browser_pairing_code)} · $code") { showPairingCode() }
        }
        val initialAddress = TeslaBrowserLink.browserAddress(app, null)
            ?: TeslaBrowserPageLinks.PAGE_DEFAULT_PHONE_ADDRESS
        val editable = HotspotExtraAddressSettings.method(app) != HotspotAddressMethod.NORMAL
        val endpoint: TextView?
        var phoneEndpoint: A2uiBrowserSelectableText? = null
        if (!compactEndpoint) {
            parent.addView(note(activity.getString(R.string.settings_browser_android_address)).withTopPadding())
            endpoint = linkText("$initialAddress:${BrowserEndpointSettings.port(app)}").also(parent::addView)
        } else if (editable) {
            val label = "${activity.getString(R.string.settings_browser_hotspot_address)} · $initialAddress:${BrowserEndpointSettings.port(app)}"
            if (endpointControl != null) {
                parent.addView(endpointControl.row(label), LinearLayout.LayoutParams(-1, -2))
                endpoint = null
            } else {
                settingRow(parent, label) {
                    HotspotExtraAddressCard(activity, indexing, colors, note, settingRow,
                        { target, title, click -> android.widget.Button(activity).apply {
                            text = title; setOnClickListener { click() }; target.addView(this)
                        } }, rerender).editAddress()
                }
                endpoint = parent.getChildAt(parent.childCount - 1) as TextView
            }
        } else if (hintReporter != null) {
            val selectable = A2uiBrowserSelectableText(activity, "browser-local-endpoint",
                activity.getString(R.string.settings_browser_hotspot_endpoint,
                    "$initialAddress:${BrowserEndpointSettings.port(app)}"))
            phoneEndpoint = selectable
            parent.addView(selectable.view, LinearLayout.LayoutParams(-1, -2))
            endpoint = null
        } else {
            endpoint = linkText(activity.getString(R.string.settings_browser_hotspot_endpoint,
                "$initialAddress:${BrowserEndpointSettings.port(app)}")).also(parent::addView)
        }
        parent.addView(status)
        localNetworkRows(parent)

        var hotspotAddress: String? = null
        val showLinks: (String?) -> Unit = { hotspot ->
            if (status.isAttachedToWindow) {
                hotspotAddress = hotspot
                copyPageLink = connectionLink(hotspot)
                val address = TeslaBrowserLink.browserAddress(app, hotspot)
                    ?: TeslaBrowserPageLinks.PAGE_DEFAULT_PHONE_ADDRESS
                val label = if (!compactEndpoint) "$address:${BrowserEndpointSettings.port(app)}" else if (editable) "${activity.getString(R.string.settings_browser_hotspot_address)} · $address:${BrowserEndpointSettings.port(app)}"
                    else activity.getString(R.string.settings_browser_hotspot_endpoint, "$address:${BrowserEndpointSettings.port(app)}")
                endpoint?.text = label
                phoneEndpoint?.update(label)
                if (compactEndpoint && editable) endpointControl?.updateLabel(label)
            }
        }

        val stateListener: (TeslaBrowserLink.State) -> Unit = { state ->
            activity.runOnUiThread {
                if (status.isAttachedToWindow) {
                    showState(status, state)
                    showLinks(hotspotAddress)
                }
            }
        }
        val keeperListener: (HotspotExtraAddressKeeper.State) -> Unit = {
            activity.runOnUiThread { if (status.isAttachedToWindow) probe(showLinks) } // the address list changes with it
        }
        val vpnListener: (HotspotAddressVpn.State) -> Unit = { keeperListener(HotspotExtraAddressKeeper.state) }
        // Only while the rows are on screen; a new render replaces them.
        val attachment = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                TeslaBrowserLink.addListener(stateListener)
                HotspotExtraAddressKeeper.addListener(keeperListener)
                HotspotAddressVpn.addListener(vpnListener)
                showState(status, TeslaBrowserLink.state) // it may have changed since build()
                showLinks(hotspotAddress)
                probe(showLinks)
            }
            override fun onViewDetachedFromWindow(view: View) {
                probes.cancel(probeToken)
                probeToken = null
                TeslaBrowserLink.removeListener(stateListener)
                HotspotExtraAddressKeeper.removeListener(keeperListener)
                HotspotAddressVpn.removeListener(vpnListener)
            }
        }
        status.addOnAttachStateChangeListener(attachment)
        // A refresh may build these rows inside a parent that is already on screen.
        if (status.isAttachedToWindow) attachment.onViewAttachedToWindow(status)
    }

    private fun showState(line: TextView, state: TeslaBrowserLink.State) {
        val (text, color) = when (state) {
            is TeslaBrowserLink.State.Listening ->
                activity.getString(R.string.settings_browser_link_listening, state.port) to colors.ready
            TeslaBrowserLink.State.PortInUse ->
                activity.getString(R.string.settings_browser_link_port_in_use, BrowserEndpointSettings.port(app)) to colors.warning
            TeslaBrowserLink.State.Failed -> activity.getString(R.string.settings_browser_link_failed) to colors.warning
            TeslaBrowserLink.State.Stopped -> activity.getString(if (TeslaBrowserLink.active)
                R.string.settings_browser_link_starting else R.string.settings_browser_link_stopped) to colors.muted
        }
        line.text = text
        line.setTextColor(color)
        val message = text.takeUnless { state is TeslaBrowserLink.State.Listening }
        if (hintReporter != null) {
            line.visibility = View.GONE
            hintReporter.invoke("service", message)
        } else line.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    private fun localNetworkRows(parent: LinearLayout) {
        val localControl = localNetworkControl
        if (localControl != null) {
            // The phone permission row is attached to the stable parent by BrowserSettingsMenu.
            localControl.refresh()
            return
        }
        when (LocalNetworkPermission.state(app)) {
            LocalNetworkPermission.State.NOT_NEEDED -> Unit
            LocalNetworkPermission.State.GRANTED -> {
                hintReporter?.invoke("permission", null)
                if (hintReporter == null) parent.addView(note(activity.getString(R.string.settings_browser_local_network_granted)))
            }
            LocalNetworkPermission.State.DENIED -> {
                val message = activity.getString(R.string.settings_browser_local_network_denied)
                if (hintReporter != null) hintReporter.invoke("permission", message)
                else parent.addView(note(message).apply { setTextColor(colors.warning) })
                if (hintReporter == null) {
                    actionRow(parent, activity.getString(R.string.settings_browser_local_network_allow)) {
                        allowLocalNetwork { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() }
                    }
                } else {
                    lateinit var action: A2uiLocalActionButtonView
                    action = A2uiLocalActionButtonView(activity, LocalSettingsAction.LOCAL_NETWORK_PERMISSION, onAction = {
                        allowLocalNetwork(action::showFeedback)
                    })
                    val host = object : FrameLayout(activity) {
                        override fun onVisibilityChanged(changedView: View, visibility: Int) {
                            super.onVisibilityChanged(changedView, visibility)
                            if (visibility != View.VISIBLE) action.visibilityLost()
                        }
                        override fun onVisibilityAggregated(isVisible: Boolean) {
                            super.onVisibilityAggregated(isVisible)
                            if (!isVisible) action.visibilityLost()
                        }
                    }
                    host.addView(action.view, FrameLayout.LayoutParams(-1, -2))
                    parent.addView(host, LinearLayout.LayoutParams(-1, -2))
                }
            }
        }
    }

    // After a denial for good Android answers a request at once, without a dialog: the button would do nothing.
    private fun allowLocalNetwork(onFailure: (Int) -> Unit) {
        val action = LocalNetworkPermission.action(LocalNetworkPermission.requestedBefore(app),
            activity.shouldShowRequestPermissionRationale(LocalNetworkPermission.PERMISSION))
        if (action == LocalNetworkPermission.Action.REQUEST) {
            LocalNetworkPermission.markRequested(app)
            requestLocalNetwork()
            return
        }
        try {
            openSystemSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", activity.packageName, null)))
        } catch (_: ActivityNotFoundException) {
            onFailure(R.string.open_this_setting_from_your_car_s_settings_app)
        }
    }

    /**
     * Resolve the Android address from the configured extra address or a hotspot probe off the UI thread.
     */
    private fun probe(show: (String?) -> Unit) {
        val context = app // The worker must not retain this card or its activity.
        val readHotspot = hotspotReader
        val extra = HotspotExtraAddressSettings.liveAddress(context)?.hostAddress
        probeToken = probes.request(
            work = {
                // An added extra address answers both links, so the interfaces need no look.
                val hotspot = if (extra != null) null
                else runCatching { readHotspot(context) }.getOrNull()?.ipv4?.firstOrNull()?.hostAddress
                hotspot
            },
            deliver = show,
        )
    }

    private fun linkText(text: String): TextView = note(text).apply {
        setTextIsSelectable(true)
        TiPlayNativeUi(activity).emphasize(this)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun TextView.withTopPadding(): TextView = apply { setPadding(0, dp(12), 0, 0) }

    private fun copy(link: String, showLegacyToast: Boolean = true): Boolean {
        // Only the phone A2UI caller passes false and can show an inline failure.
        // Preserve the upstream native caller's exception and toast behavior.
        val clipboard = if (showLegacyToast) clipboardAccess() else try { clipboardAccess() }
        catch (_: SecurityException) { null }
        catch (_: IllegalStateException) { null }
        if (clipboard == null) return false
        val clip = ClipData.newPlainText(activity.getString(R.string.app_name), link)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        if (showLegacyToast) writeClipboard(clipboard, clip) else try { writeClipboard(clipboard, clip) }
        catch (_: SecurityException) { return false }
        catch (_: IllegalStateException) { return false }
        // Preserve upstream feedback; Android 13 and later confirm a copy themselves.
        if (showLegacyToast && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(activity, R.string.settings_browser_link_copied, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private fun showPairingCode() {
        AlertDialog.Builder(activity)
            .setTitle(R.string.settings_browser_pairing_code)
            .setMessage(activity.getString(R.string.settings_browser_pairing_code_description, TeslaBrowserLink.pairingCode(app)))
            .setPositiveButton(R.string.settings_browser_pairing_code_new) { _, _ ->
                TeslaBrowserLink.newPairingCode(app)
                rerender()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    internal companion object {
        private val probes = LatestSettingsProbe<String?>("tiplay-browser-link-probe")

        internal fun awaitProbesForTest(): Boolean = probes.awaitIdle()
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).roundToInt()
}
