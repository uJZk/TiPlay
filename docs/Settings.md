# Phone settings and session contracts

TiPlay supports an Android phone with a car browser. See [Connection setup](Connection-setup.md) for driver instructions and [browser lifecycle](Browser.md#browser-session-lifecycle) for browser ownership and shutdown.

## Settings ownership

The launcher opens the session-owning host directly. The permission checklist is available from Main settings. Legacy main-page intents return to the same page. Main settings reuse that host's connection, permissions and recovery; opening settings does not suspend recovery. The phone creates no local projection Surface or native multi-finger settings gesture.

Main settings show separate CarPlay and AirPlay status, with configuration, selected iPhone and permission requirements below. Main settings lists missing runtime permissions, battery access and USB VPN consent in an actionable hint pointing to the Permission checklist. The same requirements drive the checklist; audio opt-out and USB-only/location-off choices omit permissions they do not use. Bluetooth, Wi-Fi and hotspot broadcasts refresh visible hints immediately; a one-second visible-page check catches delayed platform state and permission changes without waiting for connection recovery. Observers stop when the page detaches. Main settings links to the single-page Permission checklist; Advanced settings has no duplicate permission list. Only Main settings and Advanced settings are product settings navigation. Manufacturer, model, OEM label and MFi controls stay hidden. Upstream category APIs remain for merging, not as additional product screens. Native controls adapt to narrow windows and large text, with system-bar, cutout and keyboard insets preserving access to actions.

The Permission checklist, Main settings, Advanced settings and About share one spacing policy: 16 dp page edges, 24 dp between sections, 16 dp before field groups, 8 dp between ordinary rows and 4 dp between a control/label and its related text/input. Buttons and switches have at least 48 dp touch height and wrap to fit their text. Hidden rows and empty groups add no gaps; rebuilding a hotspot, browser-link or permission section reapplies the same policy. Network options and utility buttons stack in narrow windows or at large font scales. The first-use location and nearby-device actions present their own permission result beneath the action. After a Bluetooth-specific settings visit, a readable change in Bluetooth state is reported beneath its action; returning without a change, using the generic settings fallback or losing the ability to read Bluetooth state does not claim a change. The primary batch action similarly reports runtime-permission results beneath its button, including changed grants after returning from settings; the overall permission summary remains at the top. Android owns the system permission dialogs. System dialogs retain Android’s standard spacing.

Main, Advanced and About reuse `BrowserNativeSettingsUi.page` and its button helper.
Both phone activity hosts use `TiPlayNativeUi.applyWindow` for visible system bars,
including focus changes, so inherited fullscreen preferences cannot hide Advanced's
status bar. Their scroll containers share background, padding and inset handling.
The Debug switch has no inline description; its privacy notice appears only in the
Debug log dialog. Log and export-result windows share `DiagnosticDialogUi`.

The title distinguishes browser connection from video readiness while retaining the separate CarPlay and AirPlay states. Before an authenticated browser is live it shows **Waiting for browser connection**; a connected browser that has not reported video capabilities shows **Browser connected, checking video**. If its reported video capabilities are unusable, it shows **Browser connected, CarPlay video unavailable**, or **Browser connected** when CarPlay is disabled. Once video is ready, the title shows the receiver states without a browser prefix. Preparation,
waiting, connection, recovery and failure are distinct CarPlay phases; USB mode or
an idle controller alone cannot claim readiness. Only an actual wireless listener
reports CarPlay ready. AirPlay ready requires the receiver's `listening` state;
startup, mirroring, media playback, photos, permission failure and stopped/error
states have separate titles. During AirPlay preparation/playback and the screen-return
wait, its status comes first and CarPlay is shown as waiting for AirPlay. A background
CarPlay failure is retained internally without a misleading failure hint; after
release its actual state is shown again. Independent permission requirements and
AirPlay errors remain visible. Receiver events refresh the title without waiting for
a CarPlay event. Page-wide instructions, current requirements and problems appear at the top of the page content. Independent causes remain visible, each once, with browser permission/service blockers before connection requirements and network uncertainty. Normal stage logs and success confirmations stay out of this area. The migrated operation results appear below their triggering controls; remaining feedback and control migrations are listed in [Android A2UI](Android-A2UI.md). Switch changes use the same dismissible in-flow Material notice style as settings actions and identify the changed setting. Android 13 and later provide their own clipboard confirmation for copied browser links and diagnostic report paths; earlier Android versions show the in-app success notice. Copy failures remain in the app. Field validation stays at the edited field after typing settles or focus leaves.

The title is rendered by a local A2UI surface from the host's resolved status; the
host and receivers retain ownership of connection and media state. Connection mode,
network source, both network field-group slots, the LAN Wi-Fi settings action,
start on boot, the Main settings entries to Advanced settings and language, and several
Advanced settings controls also use local A2UI surfaces. [Android A2UI](Android-A2UI.md)
lists their current scope. Automated checks do not establish physical-device behavior.

Wi-Fi observations distinguish no Wi-Fi, unreadable SSID and a readable mismatch; missing permission or a redacted SSID never becomes “wrong network”. A missing hotspot address never proves that its switch is off. Source tokens prevent rebuilt cards from accepting stale probe results. A live authenticated browser connection clears speculative address-reachability hints even while video capability is being checked or is unsupported; independent permission/service failures remain. The open-browser hint returns if that connection expires or disconnects. Actual host transport and permission differences determine session requirements: All using USB must not be blocked by a wireless draft; a controller object alone is not a connected session. Unknown failures use neutral diagnostic guidance, without guessing their cause from text or promising a retry that is not scheduled.

`BrowserConnectionDraft` retains incomplete edits through window recreation and Advanced settings navigation. Valid text saves after 400 ms without typing; leaving Main settings applies valid pending edits. Choices apply immediately. Validation checks the selected network group, but the current save writes both groups, and USB mode bypasses wireless validation. An invalid or inactive draft can therefore overwrite saved credentials. A complete fix and coordinated wireless recovery are not yet implemented; the user allows the overall migration to be deferred or abandoned if development exceeds six hours, as recorded in [Todo](Todo.md#network-migration-boundary). Drafts contain connection parameters only, so they cannot overwrite independently saved video settings. Existing-Wi-Fi credentials and security are separate from hotspot credentials; legacy external-network selections restore to Existing Wi-Fi.

The network-source surface carries only the selected source and option labels.
The A2UI `LOCAL_FIELDS` and `LAN_FIELDS` slots render Compose Material 3 field
groups for the phone hotspot and existing Wi-Fi. The host owns the SSID and password,
which are not in either surface's model or component payload.
This is not a change to credential storage: valid credentials are saved as
plaintext strings in app-private preferences, and an incomplete draft, including
its fields as plaintext strings, can be retained in an Android saved-state Bundle for recreation. See
[Privacy](Privacy.md#stored-data-and-reports) for the app-storage and
diagnostic-export boundaries.

On the phone, the hotspot address method picker starts applying the selected method immediately; Root is applied after authorization succeeds. It shows the result below that option. Leaving Shizuku for Normal or VPN also warns that the address can remain until the hotspot restarts. The chooser stays open for its result; Android or Shizuku still owns authorization. An accepted Root operation continues if the chooser is closed. See [hotspot address methods](Hotspot-address.md) for method and authorization details.

The browser pairing-code action opens a confirmation dialog. Cancel or Back keeps the current code. Confirm replaces it using the existing browser pairing operation: an active browser session ends, the server restarts, and the old code is refused. This does not change separately stored AirPlay device trust or application identity. Use the copy action again to copy a browser link containing the new code.

The iPhone and car Bluetooth pickers use the same paired-device list format and
Bluetooth settings entry; an empty list explains how to pair. The phone's car
Bluetooth picker uses A2UI and Material 3, with operation failures beneath the
action that triggered them. Car Bluetooth
selection is stored independently and accepts only devices already
paired in Android, excluding the selected iPhone. Selecting a car saves it directly;
it does not start pairing or require companion-device authorization; selecting the
same car again requests a connection retry. First pairing
starts from the car, as described in [Connection setup](Connection-setup.md#android-car-bluetooth).
Automatic reconnection authorization and actual audio/microphone routing remain
separate from the saved selection and from the CarPlay video startup gate.

Settings requiring new negotiation notify the host through `BrowserSettingsChanges`. The host reloads current preferences and reconnects while leaving the settings page open; edits during recovery must reach the next attempt. Back performs navigation. There are no manual Connect, Reconnect or Save and reconnect actions on the product page. Debug mode applies immediately without reconnecting; its policy is in [Diagnostics](Diagnostics.md). Address and port edits follow the separate [hotspot endpoint contract](Hotspot-address.md).

## App updates

On the phone, open **Main settings → About** to select the update channel or use **Check for updates**. Stable considers published GitHub releases that are neither marked as prereleases nor tagged with a SemVer prerelease identifier; Beta also considers published prereleases. The app compares semantic versions, including prerelease identifiers, and offers a newer version only. If the installed version is a prerelease, Beta is the initial channel; otherwise Stable is initial. Changing the channel clears the old selection and starts a new check. A stable release older than the installed beta is not offered as a downgrade.

Opening or returning to the phone app schedules a check when there has not been a successful check on the current local calendar day. This includes returning to the initial setup, setup review, About or Advanced settings screen after the app was in the background. This is not a fixed 24-hour timer or a guaranteed background check at a particular time. If the receiver is busy or no validated network is available, the worker retries a limited number of times; a failed lookup does not count as a success; a later open remains eligible if the current channel has no success that local day. A manual check can be requested independently of the daily gate. A validated Internet network is required, and checks may be deferred while a session is connecting or recovering; network availability and Android scheduling can delay the result. The update connection uses the selected network without changing the route used by CarPlay.

Debug builds do not check for or offer release APK updates, because the debug app uses a separate application ID and typically a different signing key. About explains that updates are unavailable in a development build. To update an installed app in place, use the matching app ID and signing key; installing a release APK does not replace the debug app.

An available release is shown in About. Checks do not download or install an APK automatically: download and installation are separate user actions. The download is checked against the release's SHA-256 file and its package name and version code are compared with the installed app before the Android installer is opened. Android's installer remains responsible for signature and installation checks. A check failure is not evidence that no update exists.

When an additional copy is saved, About shows its path; existing downloads are not removed. Installation attempts to check any available public copy against the verified private APK. If it cannot establish a match within three seconds, an otherwise current request uses the private copy. Leaving the page or backgrounding the app during preparation cancels that attempt. After TiPlay requests the installer, **Open installer again** is an explicit retry; returning to the app is not treated as proof that installation succeeded or failed. If the installer cannot be opened, About shows an error and retains the saved path when one is available. Installer and file-manager behavior can vary by device.

These behaviors describe the current source; they do not establish a published build or physical-device acceptance.

## Connection policy

CarPlay starts and recovers only after a live authenticated browser has reported a valid viewport and usable decoder capabilities, and while **Disable CarPlay** is off. Saved viewports cannot authorize a connection. USB attachment, boot launch, Bluetooth events, permission callbacks and automatic retries use this same gate. Browser control heartbeats expire after five seconds without contact; explicit disconnect clears readiness immediately. This blocks new connection attempts without tearing down an already active session. Disabling cancels retries and closes the controller; enabling or saving a valid idle configuration can resume preparation. System background-launch policy can still block boot launch. The boot switch controls app launch only; `BootReceiver` supplies `CONNECT_AFTER_BOOT` and respects saved transport and CarPlay opt-out. After a switch change, its enabled or disabled preference is shown beneath the switch; this confirms the local preference, not a future system launch.

The CarPlay and AirPlay disable switches are independent. If CarPlay is disabled while ordinary AirPlay is active, the host retires the CarPlay controller rather than deferring that shutdown. If it is re-enabled during teardown while ordinary AirPlay remains active, CarPlay rebuilding waits for AirPlay to end and remains subject to the browser and opt-out gates. This describes source behavior; its timing and continuity still require iPhone and vehicle verification.

`BrowserCarPlaySettings` stores All, Wireless or USB independently of the current transport. All prefers an attached Apple USB device and returns to wireless after removal. USB uses the ordinary Android permission prompt; Root and Shizuku do not grant USB permissions in this product.

USB and selected-iPhone Bluetooth ACL events trigger checks. Without a controller, saved configuration and existing permissions are checked every 16 seconds. Bluetooth arrival gives failed attempts a 1/2/4/8/16-second retry sequence, then 16 seconds; repeated ACL events cannot restart that burst. Checks do not interrupt a handshake or active session or repeatedly request missing location, Bluetooth or VPN permission. No extra scan or wake lock is added by this retry policy; radio and service power use still needs measurement.

CarPlay audio is enabled by default. `BrowserCarPlayAudioSettings` independently controls opt-out; `phoneBrowserAirPlayConfig()` enables buffered music and available microphone support when audio is enabled. The switch is labelled **Play audio through iPhone Bluetooth**. Enabling it stops TiPlay from receiving and forwarding CarPlay audio and leaves audio to the iPhone's vehicle Bluetooth route. Its hint asks the driver to check that iPhone-to-car connection, which Android cannot verify; it replaces Android car-Bluetooth warnings while opted out. It does not reuse upstream `car_bluetooth_audio`. Ordinary AirPlay starts by default and has its own disable control; media and screen ownership follow [AirPlay](AirPlay.md).

## Location and video controls

Advanced settings offers **Disable browser location**, off by default. Enabling it hides
the checklist location permission entry when no other selected feature needs it, stops browser/Android location forwarding and renegotiates
CarPlay to use the iPhone's location. When browser location is enabled, it is detected/converted
on Android; until confirmation, Android supplies high accuracy GPS fixes. See
[geolocation](Geolocation.md) for quality gates and local browser caching.

The browser probes and reports its decoder capabilities automatically. CarPlay and AirPlay
select HEVC only when reported supported, otherwise H.264. The former manual HEVC opt-out
and its saved value no longer control browser negotiation. Reported decoder limits also
constrain the negotiated canvas.

## Source entry points

The implementation lives in `common/src/main/java/com/shilapi/xcertplay/`: `BrowserMainSettingsMenu`, `BrowserConnectionHints`, `HotspotOperationFeedback`, `BrowserConnectionDraft`, `BrowserAdvancedSettings`, `BrowserSettingsChanges`, `BrowserCarPlaySettings`, `BrowserCarPlayRetry`, `BrowserCarPlayWatch`, `BrowserCarPlayReadiness`, `FirstUseActivity`, `CarPlayHostActivity` and `BootReceiver`. Keep product behavior in dedicated files with small shared-session hooks.
