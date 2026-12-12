# Configuration and message validation

TiPlay has independent CarPlay and AirPlay switches. This matrix identifies the
settings, status messages and recovery behavior to review for all four combinations
on the Android phone and in the car browser. It complements [Settings](Settings.md),
[Browser](Browser.md), [AirPlay](AirPlay.md) and the device acceptance procedure in
[Testing](Testing.md#phone-and-browser-acceptance).

**Automated coverage** below names tests or component harnesses in the source tree;
it does not assert that a particular revision passed them. Consult the actual run
reports for the source under review. These tests use simulated states unless their
own documentation says otherwise. **Source review** describes behavior visible in
code without claiming an end-to-end result. **Device acceptance** identifies work
that needs an Android phone, iPhone and target vehicle browser; it remains separate
from source and desktop checks. A row covers only the scenarios described in it,
not every possible combination or translation.

The latest saved unified snapshot passed 761 Node 22 web tests and the Chromium
receiver-component checks, including the English and Chinese 320×240 idle
two-receiver status scenarios. Its Android common test task was stopped at the
memory limit without a complete XML report; no common pass or failure total can
be inferred. The preceding complete Android check had 14 common test failures;
see [Android refactor checks](Testing-Android-refactor.md). Neither snapshot nor
this matrix establishes a complete current-tree Android pass, all configuration
behavior, or physical-device acceptance.

## Configuration partitions

The phone browser exposes two independent receiver switches, three saved
CarPlay transports and two browser-network sources. Each cell below represents
both LOCAL (Android hotspot) and LAN (existing Wi-Fi): 24 static combinations
in total. The table is a review scope, not a claim that all combinations or
their translations have passed tests or device acceptance.

| Receivers | USB × LOCAL/LAN | Wireless × LOCAL/LAN | ALL × LOCAL/LAN |
| --- | --- | --- | --- |
| CarPlay on, AirPlay off | CarPlay is set to USB; the selected network still serves the browser. | CarPlay is set to wireless and uses the selected network. | CarPlay may use USB or wireless; the selected network still serves the browser. |
| CarPlay off, AirPlay on | No CarPlay startup; the selected network serves the browser and AirPlay. | No CarPlay startup; the selected network serves the browser and AirPlay. | No CarPlay startup; the selected network serves the browser and AirPlay. |
| Both on | CarPlay is set to USB and AirPlay is enabled. | CarPlay is set to wireless and AirPlay is enabled. | CarPlay may use USB or wireless and AirPlay is enabled. |
| Both off | No receiver startup; the selected network can still connect the browser. | No receiver startup; the selected network can still connect the browser. | No receiver startup; the selected network can still connect the browser. |

ALL additionally has USB present, absent and unknown states. Browser connection
and decoder readiness, active AirPlay media, permission denial, security mode,
invalid or restored drafts and connectivity changes are independent conditions;
the static 24 cells do not exhaust them. The status and acceptance rows below
identify selected coverage and unresolved ownership boundaries.

## Android settings and permissions

`BrowserAdvancedActionIntegrationTest` exercises the Main settings Advanced action
across all four receiver combinations, save-before-navigation and selected lifecycle
and delayed-action races. This coverage does not establish physical accessibility.

| Configuration or state | Automated coverage or source review | Device acceptance |
| --- | --- | --- |
| CarPlay on, AirPlay off | `BrowserMainPageTest.browserConnectionAndReceiverStatusRemainDistinctInEveryMode` covers the four receiver settings across browser states. `carPlayBluetoothControlsAndHintsFollowCarPlayAndAudioSettings` covers the CarPlay and audio opt-outs. | Check USB and wireless connections, browser audio, calls, Siri and recovery. |
| CarPlay off, AirPlay on | The same main-page matrix covers status presentation. `FirstUseActivityTest.airPlayOnlyChecklistDoesNotRequestOrShowMicrophone` and `BrowserMainHostTest.resumingAirPlayOnlyDoesNotRequestCarPlayLocationButEnablingCarPlayDoes` cover CarPlay-specific permission gating. BLE discovery uses Nearby devices permissions; LAN Bonjour remains a separate path, as described in [AirPlay](AirPlay.md#nearby-bluetooth-discovery). | Check iPhone discovery, mirroring, audio, permissions and recovery with CarPlay disabled. |
| Both on | The main-page matrix covers the settings combination. `BrowserMainPageTest.castingPrioritizesAirPlayAndDefersOnlyTheBackgroundCarPlayFailure` and `BrowserMainHostTest.carPlayOptOutAndRestoreKeepActiveAirPlayDisplayLoan` cover selected handoff and disable paths. | Check audio coexistence, screen borrowing, return to CarPlay and status timing on the actual devices. |
| Both off | The main-page matrix covers the disabled titles. `BrowserPermissionStatusTest.nearbyPermissionsFollowBothReceiversAndRefreshTheirLiveContents` and `FirstUseActivityTest.disabledReceiversDoNotRequireBluetoothAndReenablingRefreshesTheChecklist` cover the Nearby devices and Bluetooth checklist states. | Check disabling, re-enabling each receiver and returning from system settings. |
| Browser absent, connected or video capability unavailable | `BrowserCarPlayReadinessTest` covers authenticated heartbeat, viewport and decoder readiness, timeout and replacement. `BrowserMainHostTest.noBrowserBlocksStartupEvenWithCachedViewportAndAllPermissions` covers the startup gate. The main-page matrix covers the displayed combinations. | Check reconnects, sleep, process loss and a browser without a compatible video decoder. Confirm actual AirPlay and audio behavior separately; browser connection alone does not establish video support. |
| Permission denied or revoked | `FirstUseActivityTest` covers missing and permanently denied permissions; `BrowserReceiverPresentationTest` covers AirPlay's permission status mapping. | Deny and restore the relevant system permissions on target Android versions; check the explanation and recovery in each enabled mode. |
| CarPlay enabled with USB only | Source review: the checklist currently asks for Nearby devices and Bluetooth whenever CarPlay is enabled, including USB-only with AirPlay off and TiPlay audio disabled. The phone-browser CarPlay configuration also attempts to read a local Bluetooth address and falls back to the existing device identity; current evidence does not establish whether that permission can safely be omitted for every USB peer. | Check USB pairing, identity stability, calls and Siri with the relevant Bluetooth permissions denied; do not infer that Bluetooth is unnecessary from the transport setting alone. |
| Hotspot, Wi-Fi or address problem | `BrowserMainPageTest` covers hotspot-off, unknown Wi-Fi and address-warning state transitions. A live authenticated browser suppresses speculative address-reachability warnings independently of its video readiness. | Check actual hotspot, local-network isolation, VPN and network changes. A simulated address does not prove reachability from a vehicle. |
| Wireless CarPlay: no iPhone selected | `BrowserMainPageTest.wirelessWithoutASelectedIphoneFirstExplainsWhenBluetoothIsOff` covers an explicitly wireless choice with Bluetooth off and on, missing Bluetooth permission and the separate All-mode behavior. An unreadable adapter state is not treated as off. | Check Bluetooth settings, a denied and restored Nearby devices permission, pairing and selection on target Android versions. |
| All mode: USB and wireless selection | `BrowserMainPageTest`, `BrowserMainHostTest` and `BrowserCarPlaySettingsTest` cover hiding the wireless iPhone hint when the host reports wired transport and its USB device is present, and restoring it when either condition is uncertain or the device is removed. The host may report a running controller's transport or its cached next choice; neither USB enumeration nor this hint proves pairing or authorization. Source review: with CarPlay enabled, no current or background session, and connection requested, a USB detach before browser readiness can make `checkBrowserCarPlay()` return before reselecting transport. A later viewport callback can then continue startup using the earlier wired choice. Attach is also sensitive to intent and USB-list settling order. Permission or VPN results may arrive after the selected transport changes. A single transport/permission ownership and recovery contract is not yet implemented; current behavior is retained at the deferred migration boundary rather than partially patched. | Check attach and detach before and after browser connection, pending permission and VPN dialogs, rotation, wireless fallback and USB-only operation. |
| Wireless network credentials | Source review: the phone settings editor validates changed network groups independently, writes changed fields against a baseline and blocks conflicting or unconfirmed restored drafts. OPEN settings retain the stored password while the phone-browser runtime uses an empty effective password. Selecting wireless and starting wireless after ALL falls back from USB also check the saved configuration; an invalid edited draft temporarily blocks ALL, including when USB is attached. These safeguards do not make comparison and writes across SharedPreferences or processes atomic; other writers and wireless recovery remain to be verified. The user permits deferring or abandoning the broader network-configuration and wireless-reconnection migration if development exceeds six hours, without waiving compatibility with existing credentials. See [pending work](Todo.md#network-migration-boundary) and the [proposed configuration contract](Wireless-configuration-contract.md). | Check both network sources, open and secured networks, invalid edits, fast source changes, conflict/recovery behavior and All-mode USB removal. Use test credentials. |
| Car Bluetooth unavailable or not selected | `BrowserMainPageTest` covers the car selection and the audio opt-out hints, including English and Chinese text. Car Bluetooth selection is relevant to calls and Siri; browser media has its own audio path. Source review: the A2UI selection control reports current Bluetooth permission below the initiating button, and the picker reports choice, clear and system-settings failures locally. A dedicated recovery flow for permanently denied Bluetooth permission remains to be assessed. The [selection contract](Car-bluetooth-selection-contract.md) records behavior and remaining verification. | Check the actual HFP/SCO route, microphone, calls and Siri on each supported Android and vehicle combination. |
| Language and accessibility | A2UI and settings tests cover selected controls, states and layout. Android resources provide eight locales; this does not establish that every message in every mode has been reviewed. | Review all supported locales, long text, RTL, font scaling, TalkBack and the opt-out switch wording on devices. |

## Browser connection and playback

| Configuration or state | Automated coverage or source review | Device acceptance |
| --- | --- | --- |
| CarPlay on, AirPlay off | `tests/web/page.test.mjs` exercises simulated CarPlay waiting, connection, blocked and recovery states. | Check pairing, picture, touch, sound and recovery through the target car browser. |
| CarPlay off, AirPlay on | `page.test.mjs` covers AirPlay-only listening, startup, network discovery, permission, stopped and failure states, active audio/photo precedence, and intervals where the receiver and playback snapshot are read at different times. Audio startup reports AirPlay starting; a stale playing or paused state without a playback snapshot reports that the browser is waiting for a projection. An explicitly restored CarPlay source keeps its picture status despite a stale photo or mirror state. Network discovery can fail even when the phone has a network; BLE is a separate path. | Check discovery, permissions, mirroring and each supported media type on the iPhone and vehicle. |
| Both on | `page.test.mjs` and `receiver-presentation.test.mjs` cover selected handoffs, foreground fault attribution and retired CarPlay errors. When a current snapshot explicitly reports no video source or playback and CarPlay is waiting, the browser also shows the known idle AirPlay state. Connection/retry, foreground media and actionable CarPlay faults retain priority; an older snapshot missing the source does not establish that it is empty. The `receiver-ui.mjs` component harness exercises receiver messages and controls with a real DOM, but does not pair or play media. | Check transitions between CarPlay and each AirPlay media type, coexistence and return timing, including two-line status on small screens and with a screen reader. |
| Both off | `page.test.mjs` covers the two disabled receiver states and avoids inferring that a missing AirPlay status means disabled. | Check the actual page after disabling and re-enabling each receiver. |
| Pairing, disconnection and network retry | `page.test.mjs` covers simulated errors and retry countdowns; `rtc-pairing.test.mjs` covers authentication and failure paths. | Check the browser and Android local-network prompts, stale codes, lost network, a replacement browser and reconnection on the target devices. |
| AirPlay approval | `airplay-trust.test.mjs` covers media-specific English and Chinese wording and approval actions; `receiver-ui.mjs` exercises component presentation. Separate Chromium checks cover long names, keyboard scrolling, focus restoration, and simulated safe areas and zoom; these are not device tests. The existing approval deadline is unchanged, so a very long identity may not be fully read before it expires. | Check the actual iPhone request, identity, timeout and operation with a screen reader. The component harness does not establish real receiver interoperability. |
| Unsupported video and playback faults | `page.test.mjs`, `receiver-presentation.test.mjs` and `audio-notice-lifecycle.test.mjs` cover selected codec errors, source changes, audio-only failures and stale-frame/fault attribution. Audio, playback and codec notices have independent dismissal. A local media failure and a later receiver playback failure can each show a notice, even after the local notice was dismissed. The receiver snapshot does not identify the failed media owner; Android-side media setup can independently produce the same receiver failure state, so suppressing one by timing could hide a distinct error. A null playback snapshot before the receiver error can also leave the generic failure unattributed in AirPlay-only mode. When the media identity is unknown or an Android process restarts, existing snapshots cannot always identify a replacement session. | Check hardware decoding, picture correctness, continuity, performance and audio/video timing on each target vehicle. |
| Location permission and availability | `geolocation.test.mjs` covers permission denial, secure-context requirements and enabling only for an active CarPlay location request. | Check the browser permission flow, vehicle location accuracy and actual iPhone navigation. Do not treat CarPlay location as an AirPlay-only requirement. |
| Language and accessibility | Browser text is English or Chinese. The receiver UI harness covers both languages at two widths; other browser tests cover individual strings, controls and state transitions. | Review every visible state, long text and reading order with actual assistive technology. Check retry announcements, focus and system prompts. |

## Physical review procedure

1. Record the APK and browser-page versions, Android phone and OS, iPhone and iOS, vehicle and browser, network arrangement, selected audio route and granted permissions. Park the vehicle before testing.
2. For each of the four switch combinations, check a cold start, opening the settings pages, the browser connection, a permission denial and restoration, a network interruption and recovery, and disabling and re-enabling each relevant receiver. Record what each screen says and what the devices actually do.
3. With both receivers enabled, exercise CarPlay, each applicable AirPlay media type and return to CarPlay. Check that background errors do not cover the current media, and record audio, picture, control and recovery behavior independently.
4. Repeat relevant cases with the supported languages, narrow screens, large text and screen readers. Mark each configuration **pass**, **fail**, **not applicable** or **not verified**, with evidence and limitations. Do not infer physical acceptance from automated results.
