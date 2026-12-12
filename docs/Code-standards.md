# Code and naming standards

These standards guide TiPlay-owned code and reviews, including the planned
refactor. Apply them to new and changed code; do not rewrite unchanged code just
to conform. [AGENTS.md](../AGENTS.md) and the linked product contracts govern
the current implementation, including inherited-code and upstream restrictions.
Changing a contract requires a deliberate design and verification, not a rename.
Vendored and generated code keeps its own conventions and provenance.

## Design and ownership

- Start with a user need and an observable outcome. Prefer a maintained platform
  API or suitable open-source component to a new implementation; check license,
  maintenance, supported platforms, security and integration cost first. Pin
  dependencies and record provenance and local patches as described in
  [Upstream](Upstream.md) and [Build](Build.md). For a significant dependency
  or a proposed custom implementation, briefly record the alternatives,
  licensing and maintenance assessment, and why the rejected options do not
  meet the need. Reassess those reasons when updating the component.
- Give each component one clear responsibility and each resource one owner.
  Specify who starts, cancels and closes work, including listeners, timers,
  streams, native handles and browser workers. Cleanup is safe on repeated calls.
- Model meaningful states and transitions explicitly. Distinguish disabled,
  idle, connecting, connected, recovering and failed where applicable; do not
  infer success from starting asynchronous work. Results from an old session
  must not update or release a replacement session. Follow the existing
  [recovery contracts](Robustness.md#recovery-contracts).
- Bound ordinary queues, retries, timeouts and rolling diagnostic data. Keep
  ordinary slow logging away from UI, media and callback threads. The explicitly
  enabled Debug raw capture has a separate documented contract and can still
  backpressure ingress; do not describe it as nonblocking or silently change its
  capture and retention behavior. Preserve the specified media, authentication
  and privacy contracts while changing structure.
- Validate untrusted input at boundaries. Report errors at a level where a
  caller can act; preserve causes for diagnostics. Do not silently swallow an
  unexpected failure or treat cancellation as an ordinary failure.

## Names and language

- Use domain terms consistently across Android, browser, documentation and
  tests: CarPlay and AirPlay are sources; a browser session connects the phone
  and browser; a stream carries media. Name a type or function for its role,
  not its current implementation detail. Use verbs for actions and boolean
  names that state the condition, such as `isConnected` or `canRetry`.
- Include units in time, size and rate names when ambiguity is possible, for
  example `timeoutMs`, `bufferBytes` and `sampleRateHz`. Specify clock and
  ownership when crossing a boundary. Avoid unexplained abbreviations and
  generic names such as `manager`, `data` or `handle` where a specific name is
  available. Preserve established protocol terminology where it is more precise.
- Kotlin and Java: four spaces, `UpperCamelCase` types, `lowerCamelCase` members
  and `UPPER_SNAKE_CASE` constants. Prefer immutable values and restricted
  visibility. Kotlin code should use nullability and sealed types where useful;
  Java interfaces and exceptions must state ownership and failure behavior.
- JavaScript: follow the surrounding module format; use `const` by default and
  `let` for reassignment, `lowerCamelCase` members and `UpperCamelCase` classes.
  Handle rejected promises and cancel timers/listeners when their owner ends.
  Keep DOM text as text; do not insert untrusted content as HTML.
- C and C++: follow the surrounding native library's style, use fixed-width
  types at binary interfaces and document buffer lengths, ownership and thread
  affinity. Check JNI allocation and exception results. Use RAII in C++ and
  explicit cleanup paths in C; do not allow exceptions to cross C or JNI
  boundaries. Avoid allocation, blocking and unbounded work on media callbacks.
- Use existing formatter and lint configuration where present. Otherwise follow
  neighboring code; avoid unrelated reformatting. When the user has authorized
  discarding old ordinary settings, their keys and values may be reset without a
  migration. Preserve compatibility with existing pairing trust, app identity and
  network credentials; design and verify their preservation before switching
  storage. Handle diagnostic files separately under their own retention and
  recovery contracts. Independently assess device and browser protocol
  interoperability, Android application identity and signing, and upstream
  identifiers before changing them. Existing upstream and product rules remain in
  [AGENTS.md](../AGENTS.md).

## Logs and diagnostics

- Record state changes and actionable failures with a stable event name, relevant
  component and session/generation identifier, outcome and reason. Include units
  for numeric fields. In ordinary logs, avoid recording each frame or packet;
  rate-limit repeated failures and retain a count so a flood does not hide the
  cause. The explicitly enabled Debug raw capture is an exception, subject to
  its documented consent, privacy, storage and failure-handling rules.
- Ordinary logs must not contain credentials, pairing codes, tokens, raw media or
  unnecessary personal identifiers. Follow the existing redacted Standard and
  explicitly opted-in unredacted Debug policies in [Privacy](Privacy.md) and
  [Diagnostics](Diagnostics.md); do not silently change capture or retention.
- Logging is best effort: bounded admission, storage and export must not stall or
  crash the primary operation. Make truncation, dropped records and partial
  exports observable. If export fails, preserve recoverable evidence according
  to the documented capture lifecycle. Test error paths without requiring real
  credentials or private media.

## User-facing text

- Build Android app-owned controls with the bundled A2UI components and Jetpack
  Compose Material 3. Use Android's own permission, VPN authorization and
  installation screens where the system requires them. Put operation feedback
  immediately below its triggering control, and page-wide notices at the top of
  the page; keep the control and feedback accessible to screen readers. Keep
  credentials, pairing links and other sensitive values in local UI state, not
  A2UI data models, action payloads, test tags or ordinary logs.
- Use Apple system settings as a writing reference: describe the user's task or
  current state in familiar words, with a calm tone, concise labels and an
  actionable next step when needed. Avoid implementation details, blame,
  exclamation marks and vague failures. Name CarPlay or AirPlay only when
  relevant to the current state.
- Use iOS 26/27 as visual references for the browser while keeping layouts,
  accessibility and performance appropriate to supported car browsers. These
  references are design direction, not claims about official implementation or
  a particular iOS 27 feature.
- Keep terms and actions consistent across Android and browser. Use localized
  resources and meaningful context for translators; respect existing locale and
  accessibility requirements. Do not hard-code English in a user-facing path.
- Review labels, empty states, permissions, errors and recovery messages in each
  meaningful configuration, including CarPlay only, AirPlay only, both enabled
  and both disabled. A message must match the active capability and state, and
  its proposed action must actually be available. Use [Configuration and message
  validation](Configuration-validation.md) to track Android and browser cases,
  evidence and gaps; the existing matrix does not establish complete coverage
  of every message, configuration or translation.

## Verification

- Test behavior at boundaries and failure modes, not private implementation
  details. Cover state transitions, stale callbacks, cleanup, retry limits and
  privacy for changed behavior. Add configuration cases when capabilities or
  their interactions change, including the single-mode cases above.
- Preserve meaningful regressions and protocol fixtures. Run the checks required
  by [AGENTS.md](../AGENTS.md), plus focused checks appropriate to the change.
  Record failures and environment limitations accurately. Automated tests do not
  prove device interoperability, audio quality or vehicle behavior; use the
  physical acceptance boundaries in [Testing](Testing.md).
