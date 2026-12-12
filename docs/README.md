# TiPlay documentation

Start with the [English README](../README.md) or [简体中文](../README.zh-CN.md).

## Using TiPlay

- [Install and connect](Install.md): APK, permissions, first connection and sound.
- [Connection setup](Connection-setup.md): Android hotspot, Existing Wi-Fi and USB.
- [Hotspot address](Hotspot-address.md): Tesla reachability and Standard/Root/Shizuku/VPN methods.
- [Browser](Browser.md): pairing, controls, picture, audio and browser restrictions.
- [AirPlay](AirPlay.md): casting, device approval and supported media.
- [Diagnostics](Diagnostics.md): exporting reports and interpreting the performance monitor.
- [Privacy](Privacy.md): stored data, permissions and local-network protection.

## Development

- [Code and naming standards](Code-standards.md): design, implementation, diagnostics, user-facing text and verification.
- [Android A2UI](Android-A2UI.md): Android UI boundaries, renderer evaluation and migration acceptance.
- [Build](Build.md) and [Windows containers](Wlsc.md): toolchain, runtime identity, signing and updates.
- [Audio evidence](Audio-evidence.md): Debug trigger/waveform capture, extraction and CPU attribution limits.
- [Audio tempo](Audio-tempo.md): live audio buffering, decoder priority, AVPlayer URL playback ownership and verification limits.
- [Browser WASM](Browser-wasm.md): execution boundaries, module ownership, complete upstream libraries and performance verification.
- [Settings](Settings.md): drafts, immediate apply and connection recovery.
- [Robustness](Robustness.md): ownership, cancellation, bounded recovery and audit remediation.
- [AirPlay startup audit](AirPlay-startup-audit.md): Android service publication, browser readiness, lock order, first-presentation delivery and evidence limits.
- [Geolocation](Geolocation.md): browser coordinate evidence, Android conversion and detection and iPhone forwarding.
- [Testing](Testing.md), [Android refactor checks](Testing-Android-refactor.md) and [Todo](Todo.md): automated checks and pending physical acceptance.
- [Configuration validation](Configuration-validation.md): receiver combinations, status messages and device acceptance matrix.
- [CarPlay DataChannel contract](CarPlay-DataChannel.md): reliable WebRTC transport, SRP-authenticated SDP binding, framing/credit and independent timing.
- [WebRTC roadmap](WebRTC-roadmap.md): formal root deployment, four playback profiles, preserved experimental playback/source-cadence evidence and remaining physical acceptance.
- [Upstream](Upstream.md): dependencies, provenance and merge policy.
- [Third-party notices](Third-party-notices.md): credits, licenses and experimental authentication data.
- [README presentation](Readme-presentation.md): bilingual feature list, screenshots, source notes and verification boundaries.
- [Contributor instructions](../AGENTS.md), [changes](../CHANGELOG.md) and [security](../SECURITY.md).

Keep one stable page per topic. Filenames start with a capital, use hyphens, and omit dates;
conventional entry files and legal/vendor names are exceptions. The latest [code sweep](sweep-2026-11-23/README.md) and
[documentation sweep](docs-sweep-2026-10-26/README.md) record their results; the earlier code-sweep delivery record remains linked as historical evidence. Earlier implementation notes, validation logs and release diaries remain in Git;
[upstream releases](https://github.com/shihabal3amri/DiPlay/releases) describe the separate upstream product.
