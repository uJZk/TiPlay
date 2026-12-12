# Wireless configuration authority: implementation proposal

Status: optional design for review, **not implemented or verified**. A full migration
is not required if its development would exceed six hours; preserve existing trust,
application identity, and saved credentials in other work. This document contains
no real credentials. It describes the phone + car-browser product, while preserving
shared upstream/head-unit code. Line numbers below identify the audited revision;
repeat the searches before implementing.

## Outcomes and boundaries

1. An accepted wireless configuration is an internally consistent snapshot, never
   a mixture of two edits. Do not silently discard either saved network, pairing
   trust, the existing Android application/signing identity, or the selected iPhone.
2. Invalid or uncommitted drafts cannot be represented as successfully saved. They
   cannot overwrite either saved network. A wireless controller cannot start or
   recover with an obsolete accepted snapshot after its authorization is revoked.
3. ALL chooses USB or wireless based on the actual transport and current lifecycle.
   A missing, invalid, unreadable, migrating, or failed **wireless** configuration
   must not block the wired USB path. USB permissions/VPN, browser readiness and
   actual device authorization remain independently necessary.
4. Existing trust/identity data and credentials are preserved across app upgrade.
   Do not clear or rewrite `xcertplay_airplay` or `diplay` wholesale. Device
   loss, app data clearing, uninstall, signing-key changes, and system backup
   restoration are separate problems; this plan does not claim to solve them.

If the entire snapshot is unavailable, its last requested mode is also unknown.
Provide a recoverable explicit USB-selection path (or a separately reliable,
non-secret mode record with defined consistency) that does not require a readable
wireless snapshot. Do not silently infer ALL or overwrite a user's mode from a
USB event. Actual wired startup still requires its normal readiness and grants.

## User-visible edit contract (proposed; settle before UI implementation)

- Prefer a visible draft with an explicit save/apply action: saved state changes
  only once the selected network and applicable phone/transport settings validate.
  Explain an invalid field next to that field; an action result belongs immediately
  below its trigger. Keep page-level notices at the top. Use local A2UI components
  rendered with Compose Material 3 for app-owned controls.
- An unfinished draft does not change the accepted snapshot. A currently active
  session may continue with the previously accepted configuration while a draft is
  being edited, provided the UI does not present the draft as saved or in use.
  On process restart without a durable draft, return to the last committed
  configuration and show no claim that the unfinished draft was saved.
- On a deliberate commit, revoke the old wireless lease before publishing the new
  configuration, retire old wireless work, then start the newly accepted session
  when prerequisites are met. An alternative auto-save design requires explicit,
  tested semantics for invalid intermediate values and durable revocation; do not
  assume the current 400 ms debounce already provides those semantics.
- Keep both network groups. An OPEN choice supplies an empty effective password to
  the network API; preserve an earlier saved secret separately unless the user
  explicitly replaces/forgets it. Ensure this policy is actually implementable
  without confusing a new empty secret with an existing one.

## Authority and transaction

- One coordinator owns a versioned snapshot: store identity (fresh opaque ID),
  monotonic revision, requested mode (USB/WIRELESS/ALL), wireless source including
  supported upstream P2P semantics, both network names/security/credentials,
  relevant band/channel/P2P parameters, and the selected iPhone reference. Enumerate
  every `CarPlayRuntimeConfig` field that can change wireless resource creation;
  either include it in the revision or explicitly coordinate its own invalidation.
  Trust records and Android application identity remain in their original owner.
  Store ID and revision do not detect a rollback of the entire store to an older
  copy; do not promise rollback protection without a separate trusted monotonic
  anchor. Every process restart invalidates prior in-memory leases.
- Writes are serialized; a writer supplies its base store ID/revision. Stale windows,
  restore callbacks and import requests receive a conflict and must reload rather
  than overwriting newer values. Compare secrets only in memory as necessary and
  never include values in logs, exception messages, metrics, diagnostic exports,
  object `toString`, or test failure output.
- The snapshot is a **single durable atomic unit**. SQLite, a carefully validated
  AtomicFile implementation, or a suitable existing DataStore are implementation
  candidates, not assurances by themselves. Require safe process restart,
  non-partial replacement, bounded serialized I/O off the main thread, verified
  error behavior, cross-process exclusion if any supported variant adds a process,
  and a documented rollback/recovery rule. Confirm actual dependencies and Android
  version support before choosing. Do not add a second authority while old readers
  and writers remain live.
- SharedPreferences `commit(false)` is not a safe transaction rollback: memory has
  already changed and an unrelated `apply()` to the same preferences can later
  persist that changed map. Current local SSID/password/security are separate
  `apply()` calls; joining those into one editor is a limited improvement only.
- For a commit, prevent new leases on the old revision; invalidate and retire its
  active wireless controller/work; serialize and durably write the replacement;
  publish a lease only after a successful write and authoritative read. An exception,
  failed/ambiguous write, or conflicting revision publishes no new permission.
  While the process remains alive, block wireless and explicitly reconcile the
  durable snapshot; retain usable drafts and expose a retry/recovery action.
  Never silently mark an indeterminate result as success or reauthorize the old
  snapshot: only reissue its lease after the durable state is confirmed and the
  user-visible cancel/retry semantics permit it.
- Crash boundary: an intent lost before *any* durable revocation/transaction can
  be recorded is unknowable after restart. Define the acceptance point and message
  accordingly. If a started commit must remain blocked after restart, first persist
  a durable pending/revoked marker and test crash recovery around it. If even that
  marker cannot be written, no implementation can infer that lost intent after a
  power loss; either revert visibly to the last committed state under the explicit
  draft contract above, or use a documented conservative startup policy. Do not
  claim stronger guarantees than the persistent evidence provides.
- If storage is corrupt, unavailable, inconsistent, or import cannot be decided,
  use the available evidence to distinguish it from a fresh install. If all
  evidence was removed, a fresh install and cleared/lost data may be impossible
  to distinguish; do not claim otherwise. Keep any surviving original data, block
  wireless, preserve USB, show a recoverable state, and avoid automatic reset. If a durable
  marker and data disagree, reconcile against the documented transaction protocol,
  not a guessed default.

## Legacy import and retained data

1. Inventory runtime writers/readers and launch-mode normalization in **each**
   supported variant. Establish one process-wide migration barrier before any
   network writer, backup import, startup, receiver or background session can
   observe or change the data. If another process can access it, use real
   cross-process coordination or explicitly exclude that variant from rollout.
2. Read the old files without mutations. In particular,
   `AirPlayPersistence.loadWirelessHotspotMode` (around 397–404) writes a
   normalized value while reading, so it cannot be the import reader as-is. First
   account for old launch policy and LOCAL_ONLY_HOTSPOT normalization, P2P, absent
   keys, defaults, OPEN vs secured, nonempty legacy secrets and malformed values.
   Read source and security from `tiplay_browser_network`, mode from
   `tiplay_carplay` and `xcertplay_airplay`, both credential groups from
   `xcertplay_airplay`, and selected phone from `diplay`.
3. Never pretend separately read legacy files form an atomic snapshot unless **all**
   writers are quiescent. Freeze/re-route them before reading. A background settings
   backup server import runs on worker threads and must be included. Preserve the
   old data unchanged; on inconsistent/invalid input retain it for recovery, with
   wireless blocked rather than replacing it with empty values. Freezing prevents
   new races but cannot prove that an older version did not already persist a
   torn combination of individually valid values. Treat ambiguous history as
   low-trust and require a defined review/recovery path, not a claim that the
   original intent was reconstructed.
4. Write and re-read the new authoritative record atomically; only then record the
   migration/authority switch in a way recoverable after a crash. On all failures,
   retain old files and allow USB. Do not continuously mirror secrets into two
   authorities or fall back to legacy readers once the switch has occurred. If
   record and switch marker are separate durable writes, specify precedence and
   idempotent behavior at every intervening crash point.
5. Review plaintext copies, journals/backup files, retention, deletion, file
   permissions and every variant's backup/extraction rules. The mobile manifest
   currently has `allowBackup=false`; automotive declares `allowBackup=true`.
   Common backup rule resources exclude root, files, databases and preferences,
   but verify the **merged** manifest/resources for each built variant. The
   settings web backup intentionally excludes pairings and SSID/password; retain
   that boundary.
6. Define the supported upgrade/downgrade and concurrent-version scope explicitly.
   An old process or downgraded APK can bypass a new in-process barrier and modify
   legacy storage; either exclude that state and provide recovery, or implement
   coordination that actually spans versions/processes. Do not assert safety
   based on a mutex the old code does not acquire.

## Current write and import inventory to route through the coordinator

- `BrowserConnectionDraft.save` (49–59) writes both groups, selected source,
  security, phone and mode; `BrowserConnectionEditor.applyChanges` (38–44)
  validates only the selected source, while USB validation currently returns no
  error. `BrowserMainSettingsMenu` (181–186) saves mode before validation.
  Do not keep `baseline = draft.copy()` for fields not actually committed.
- `BrowserCarPlaySettings.saveMode` (17–20),
  `BrowserExistingWifiSettings.saveSecurity`, and
  `AirPlayPersistence` network setters are direct writers. Make reads pure;
  preserve unrelated AirPlay preference writers and pairing/trust values.
- `BrowserSettingsPolicy.activate` (11–16) migrates the old default launch
  mode by writing `wireless_enabled`; `AirPlayPersistence.loadWirelessHotspotMode`
  itself normalizes and writes on read. Migration must account for both before
  a pure import snapshot is sampled.
- `CarPlayHostActivity.onCreate/onNewIntent` (about 904–910, 1249–1260)
  write wireless mode for USB handling; `persistMenuSettings` (3576–3592)
  writes a cached mode and both credential groups. The latter belongs to the
  legacy head-unit menu rather than the ordinary phone main page, but remains a
  shared writer and its behavior needs an explicit compatibility path.
- `DiPlayActivity` writes existing-Wi-Fi credentials (4163, 4198), manual
  credentials/security (4339–4341), hotspot mode (5877), transport mode (6239),
  and selected phone (6285). `BrowserConnectionDraft.save` also writes phone.
  Include any additional callers found by a fresh production-source search.
- `SettingsBackupCodec.import` (93–133) directly applies allowlisted
  `wireless_enabled`, `wireless_hotspot_mode`, `manual_hotspot_security`,
  band and channel, but excludes credentials and trust. Its server callback in
  `DiPlayActivity` (2788–2791) runs on a connection thread. Server requests are
  serialized with each other but do not share a lock with main-thread edits.
  Route those settings as a coordinator transaction or reject/defer conflicting
  network fields; do not accept a security mode that invalidates retained secrets
  without an explicit, validated outcome. Update export semantics as needed
  without exposing network or identity secrets. The codec currently grants
  `diplay_car_hotspot` a whole-file policy; use an explicit reviewed key
  allowlist and test that future sensitive keys cannot enter import/export.
- The ordinary mobile About/Advanced routes use product pages that do not expose
  the old backup screen; the old pages and exported Activity remain. Do not assume
  they cannot be reached through an explicit intent or a supported legacy path.
  Host resume reloads preferences but its settings listener receives an explicit
  broadcast, not all preference writes; the main page's `refresh` does not reload
  its draft. These behaviors cannot substitute for revision/conflict handling.
- Also audit lifecycle restoration, platform backup/restore, reset/clear actions,
  settings services/listeners, Wi-Fi Direct controls and changes to phone selection.
  Treat an inventory as complete only after code search plus variant-specific call
  graph tests; do not infer it from the phone UI alone.

## Lease ownership and actual entry points

Use an immutable lease containing authority ID/revision and a unique session
generation. Coordinator ownership makes revocation and resource acquisition
linearizable; a plain `if (version == current)` immediately before an async call
has a check/use race. Do not hold a global lock while waiting for Android permission
dialogs, network APIs, I/O, or controller shutdown. Instead pin/claim the work,
recheck at acquisition, propagate cancellation into workers, and retire resources
by their actual owner. A revoked in-flight Android call may complete; safely close
the resource it returns before allowing replacement ownership.

Pinning and rechecking are not themselves a proof: define the exact serialization
point shared by revocation and each side effect. If an Android operation cannot be
interrupted, conflicting new wireless ownership waits until cancellation/retirement
is confirmed. A missing callback or failed cleanup becomes a bounded, recoverable
blocked state, never permission to seize the same resource after a timeout. A late
result can release only the resource owned by that generation, never its successor.
Define conservative recovery after process death when ownership of an OS resource
cannot be established.

- Funnel `CarPlayHostActivity.checkBrowserCarPlay` (6148), viewport/launcher
  callbacks, `onNewIntent` (1234), `applyBrowserSettings` (3633),
  `requestStartupPrerequisites` (1075), permission/VPN return callbacks,
  `maybeStartCarPlay` (6172), and `startCarPlay/createRuntimeConfig` (5727+)
  through transport selection and lease validation. A callback must carry the
  launch's identity and become harmless if mode, owner, revision, lifecycle or
  request generation changed; it must not accidentally grant a new request.
- `adoptBackgroundSession` (5641), teardown completion, retry/reconnect,
  AirPlay-display return and USB attach/detach must re-resolve transport and
  compare ownership. Never adopt a stale wireless controller. An ALL-mode USB
  attachment before a browser viewport exists must be re-evaluated when the
  viewport arrives; the current check can return before updating transport.
- `CarPlayController` retains an immutable runtime config. Its async
  `startPhone → startWireless` (1442–1478), `restartWireless` (1481–1500),
  and existing-Wi-Fi network-change callback (about 2701) can bypass the host.
  Integrate the lease into controller cancellation, not only Activity checks.
  `runWireless` obtains radio ownership and starts hotspot (1513–1570);
  manager adoption/start (2699–2731), listener/Bonjour, Bluetooth, channel and
  endpoint setup must all respect invalidation and retire owned resources.
  Existing per-controller wireless generation/closed checks do not establish
  that the **configuration** remains authorized.
- `reconnectBrowserDisplay` (633–677) retains wireless resources and rebuilds
  Bluetooth bootstrap; `startWirelessTunnelControl` (1947+) uses an existing
  endpoint. Decide and test whether each continues for the same valid lease;
  configuration replacement must prevent new work on the retired one. The
  AirPlay display occupancy gate is not a configuration lease.
- Resolve USB mode independently. Never require the wireless lease for a wired
  controller; ignore an obsolete wireless permission result after USB wins. When
  USB is removed from ALL, obtain a *current* valid wireless lease before fallback.
  A USB state that is unknown does not prove the wired route is available.

## Staged implementation and acceptance gates

1. Inventory/pure reading and write tests using synthetic values. Add no second
   authority yet. Define draft UX, migration classification, scope of each
   revision and recovery semantics. Audit backup and platform variant rules.
2. Implement and test a store/coordinator in isolation, including real backend
   fault injection and crash-point tests. Exercise conflicting writers and legacy
   import while writers are frozen. Preserve both old network groups and trust.
   Do not ship it as authoritative until every writer/reader can move together.
3. Introduce revocable transport/session lease plumbing at controller resource
   boundaries, including background adoption and delayed callbacks. Test with a
   fake coordinator first; retain existing USB behavior.
4. Switch all reads/writes, settings-backup import and supported upstream paths
   behind one barrier. Perform the one-time import and authority switch with a
   restart-safe protocol. Ensure a write failure cannot become false UI success.
5. Implement the agreed A2UI draft/commit controls and localized action feedback;
   test all CarPlay/AirPlay combinations, mode/source switches and multiple windows.
   Validate selected and unselected networks separately.
6. Run required repository Android unit suites, lint and all three debug builds;
   run web tests if web assets change. Use real Android/iPhone/vehicle acceptance
   for Bluetooth, permissions, VPN, USB hotplug, hotspot and actual reconnection.
   Passing simulated tests is not device interoperability.

Minimum focused cases: valid/invalid LOCAL and LAN, WPA2/WPA3/OPEN, P2P and legacy
normalization; switching sources while an inactive draft is invalid; USB mode and
ALL with a missing or corrupt wireless store; late USB attach/removal around
viewport readiness and pending permission/VPN; two simultaneous pages and backup
import; repeated callbacks after rotation and process recreation; controller
creation/start, MFi delay, Wi-Fi change, display reconnect and background adoption
with a lease revoked at each boundary; failures before/after each durable write,
restart after interrupted import/commit, and retained pairing/identity/credentials.
Use synthetic credentials only and assert no sensitive values enter diagnostic logs,
exports or error strings.
