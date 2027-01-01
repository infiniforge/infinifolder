# InfiniFolder
InfiniFolder is InfiniForge's Android file manager, filesystem browser, and resource-navigation hub.
It composes shared storage libraries and exposes documented Android provider contracts; media
playback and broad document viewing belong to companion apps. See the [application scope and
implementation status](docs/APPLICATION.md).

Runtime handler discovery: [interfaces, dependency audit, processing chains and verification](docs/runtime-capabilities.md). Libraries and linked viewer modules publish their own capability providers; linked library dependencies remain explicit.

Architecture: [current ownership and interfaces](docs/architecture.md), with [ownership and tested migration checkpoints](docs/infinistream-migration.md). Existing working features and data-safety guarantees remain requirements at every stage.

An Android file browser with interchangeable storage providers, browsable archives/disk images, and independent companion viewer/editor applications. Android SAF identities remain opaque; source permissions and format limits are checked through shared provider contracts. Original InfiniFolder code is licensed under MIT; bundled components retain their own terms. See [LICENSE.md](LICENSE.md).

## Current functionality

- Local shared/removable storage, user-granted SAF sources, SFTP, FTP/FTPS, SMB and WebDAV. **Raw USB drives** browses unmounted USB mass-storage devices using the same filesystem readers as disk images. Raw access starts read-only; writing requires an explicit unlock and a supported writable filesystem. See [USB storage](docs/usb-storage.md). Virtual root groups accessible saved connections in **Network**, backed by one `.iflink` per connection under `/infini/folder/Network`; credentials stay separate and are never exposed in link labels.
- List, regular Grid, and Staggered Icons browsing, plus the navigation tree, breadcrumbs, persistent pinned targets, hold-to-drag files/selected sets and hover navigation. Same-device drops move; different/unknown devices copy. Drops onto pinned containers default to copy; empty pin-board space creates one link per drop. Two-finger rectangle selection leaves one finger available for scrolling. See [browser view modes](docs/navigation-menus-disk-usage.md#browser-view-modes).
- Directory Properties keeps metadata visible when Android or a provider denies a recursive folder scan. Size/count totals show Unavailable with the reason; closing the dialog cancels the scan. See [behavior and validation](docs/directory-properties.md).
- Shared nested File/Edit/View/Select/Settings menus; wildcard/regex selection; alphabetical, MIME, size, modified-time, and last-used sorting in either direction; configurable floating/embedded tint and border defaults with per-directory `.folder.xml` overrides; supported new-document/archive templates. Recursive name search is available from the main, floating, and embedded browser toolbars, with optional traversal into supported archives and filesystem images.
- MIME-driven icons, application-package opening and explicit Browse for packaged containers such as APK/LOVE. Native links and .iflink shortcuts share resolution protections.
- Macintosh containers include DMG, sparse images, Disk Copy 4.2, StuffIt, BinHex, MacBinary, AppleSingle, Compact Pro, PackIt and XAR; see [Macintosh format coverage](docs/macintosh-formats.md).
- STL and G-code files have model/toolpath thumbnails from libinfinemesh and open in the separate InfiniMesh viewer when installed.
- InfiniFolder bundles image and hex/raw-media inspectors. Text, Markdown, HTML, PDF, CSV, EPUB/document and font viewing is handled by the separate InfiniScribe application; audio/video playback is handled by InfiniMedia. From a directory or supported container, **Queue all media in InfiniMedia** sends the directory identity to Media. InfiniMedia uses libinfiniselect’s directory listing API to recursively find supported audio, video and image items and sort them alphabetically. InfiniFolder forwards supported resources to the matching companion app when installed, or uses the user's external-app choice.
- Image animation includes IFF color cycling, indexed FLI/FLC, PNG-based MNG/APNG and platform GIF/WebP playback, with shared thumbnail decoding. Format subsets and device checks are documented in [image animation](docs/image-animation.md).
- Unidentified binary data opens in the hex explorer; valid raw-media sidecars restore PIC/WAVE configuration. Known formats retain their viewer/container routes. See [hex and raw-media behavior](docs/hex-editor.md).
- Capability-aware transfers, cancellation, per-file/overall progress, remembered optional copy verification, foreground execution and background completion notifications. Successful progress dialogs dismiss automatically; warnings/errors remain reviewable.
- ZIP/TAR and supported compressed-container writes use staged rebuild/publication. FAT image batches avoid committing each small file separately. Ext2/3/4 images have a guarded native writer with internal moves and ext3/4 journal support; see [scope and validation](docs/ext-image-writes.md). Other formats have explicit read-only/subset limits.
- FAT deleted-file copy-out and partial recovery with uncertainty reports; current-folder disk usage graph with animated folder navigation and live scan totals.
- Shared 200 MiB disk cache, LRU eviction before capacity prompts, separate individual-file limit and six-hour idle expiry. Unfinished editor work is protected outside disposable cache.
- Folder Properties opens a separate **Folder configuration…** editor for category icons, default sorting and list/rectangular/staggered layouts. Only **Save** writes the per-directory `.folder.xml`; other settings are preserved.
- Light/dark/system themes, configurable icons, previews and hidden-file display. Toolbar activity light: green reads, dim green load waits, red file work, amber verification. Tap for operation details.

Applications maintain their own standalone builds and documentation. The
[ecosystem map](docs/ECOSYSTEM.md) records implemented and planned components,
including the independent viewer/editor, launcher and emulator projects. This
repository fetches libraries only; companion apps are never Gradle dependencies.
The [architecture audit](docs/architecture-audit.md) retains historical verification.

## Standalone build

Application ID `com.infinifolder`: minSdk 26, compileSdk 36, targetSdk 35.
Install JDK 17 or 21, Python 3, Rust/Cargo, Android SDK platform 36/build tools 35.0.0,
NDK 27.2.12479018 and CMake 3.22.1. Set `ANDROID_HOME` or `sdk.dir` in this
checkout's untracked `local.properties`.

```sh
git clone https://github.com/infiniforge/infinifolder.git
cd infinifolder
./build.sh --max-workers=1 --console=plain
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Add
`-PtargetAbi=arm64-v8a` to restrict application packaging. `./build.sh` fetches
this app's dependencies, builds the debug APK and runs app/hex unit tests; on Termux it also runs the native storage integration suite. Additional arguments go to Gradle.
The wrapper pins Gradle 9.7.1 and its distribution checksum. Source dependencies
are pinned by Git submodule commits and `dependencies.lock.json`, including their
transitive closure. No other application is cloned or required. Library checkout
paths are inside this checkout; the bootstrap rejects dependency symlinks and
refuses to overwrite changes when switching revisions. One exact app-level commit
is selected for each shared library; it must descend from every linked library's
declared dependency commit.

On Termux install its JDK, Python, clang, aapt2 and native dependencies documented
by the individual libraries. The build script configures the installed native aapt2; direct Gradle calls need
`android.aapt2FromMavenOverride` set to that executable. Native builds use the environment's toolchain
prefix rather than a fixed device path. The current Termux JNI packaging supports
arm64; standard desktop builds use the NDK.

For native filesystem regression tests on Termux, also run
`./gradlew :storage-engine:testDebugUnitTest`. Their Linux host-JVM JNI setup is
deferred; Android APK cross-compilation remains separate. See the
[Folder build guide](docs/android-builds.md); each companion README documents its own standalone build.

## Storage service

Infinifolder exposes advanced storage through the grant-checked Android
DocumentsProvider at `com.infinifolder.documents`. Third-party applications can
use standard SAF document/tree requests or the lightweight
[libinfiniselect](https://github.com/infiniforge/libinfiniselect) library. Native
random access is retained through proxy descriptors where supported; sequential
sources remain streams. Receiving apps do not include the storage engines.
The floating picker and temporary relay references remain supported.

Version 0.1.1 pins the corrected libinfiniselect grant handoff. The relay validates
the requesting application's grant before opening storage with InfiniFolder's
own Binder identity, so clients do not need the underlying SAF grants or saved
backend credentials. Access failures and stream/positional opens are recorded in
the diagnostic log. When updating remote-playlist clients, install this provider
update as well; client library updates cannot replace an installed storage service.

The 0.1.1 Android build passed `./build.sh --console=plain` on Termux: 53 app,
91 storage-engine and 16 hex-viewer unit tests passed. The packaged manifest
reports version code 2. Cross-application grants and remote reads still require
device acceptance; a successful build does not establish those runtime results.

Version 0.1.2 corrects the relay's manifest permissions. Its token paths require
an internal signature permission or an Android URI grant; the authority-root
resolver remains public. Clients do not request the internal permission. With
the previously unprotected paths, Android could skip recording ordinary grants,
and the relay's explicit grant check then rejected client reads. The resolver now
grants access as the provider owner to the framework-verified calling package,
and checks that the grant exists before returning a link. Keep the clients'
authoritative URIs; they are not replaced by these temporary access links.

Install the updated Infinifolder APK and reselect a file or reopen its
authoritative location in Scribe/Media to obtain a fresh grant. The 0.1.1 clients
can use this provider update. See the [permission regression and validation
limits](docs/storage-validation.md#relay-permission-regression) for executed checks.


## Diagnostics

In debug builds, choose a dump folder in Debug dump settings under Settings, or use a folder's **Use as debug dump folder** action. The toolbar insect button offloads a screenshot, log and JSON to that folder and refreshes the listing. ADB is unnecessary. Logs/screenshots can contain filenames and visible content.

## Limits and documentation

Android storage permissions still apply. Magnet links have read-only torrent browsing and selected-file copying. Downloads and continuation have owner confirmation; broader provider/interruption checks and seekable on-demand piece reads remain open. NFS/cloud providers are not implemented. Operation queues are process-local. Nested write chains, complete metadata fidelity and several filesystem subsets remain limited. Compressed writes rebuild; they are not in-place compressed random edits. Live VM reads are not snapshots. Core cache/external-editor behavior is owner-confirmed; expiry, provider and interruption variants still need focused checks.

Start with the [documentation index](docs/README.md), [architecture](docs/architecture.md), [format coverage](docs/file-formats.md), and [task list](docs/feature-todo.md). Historical audit/test evidence is retained with its revision.

## Reusable library sources

The source lock includes Stream, Select, Core, Store, Vault, Sound, Canvas, Scribe,
Video, Meta and UI. Responsibilities, transitive edges and repository links are
in [the architecture report](docs/architecture-audit.md). Run the dependency
bootstrap before building; individual libraries also have standalone build and
test workflows. The icon theme is pinned within UI. No application submodule is
included in this repository.

## Build environment discovery

`./build.sh` honors `ANDROID_HOME`, `ANDROID_SDK_ROOT` or this checkout's `local.properties`. With none configured, it discovers an installed SDK in `~/android-sdk`, `~/Android/Sdk` or `~/Library/Android/sdk`, and reports a clear error if absent. It does not install an SDK or write local configuration. On Termux it passes the installed native `aapt2` explicitly and defaults arm64 packaging to `arm64-v8a`; explicit Gradle arguments can override that default. Direct `./gradlew` invocation still requires SDK/tool configuration.

Run `python3 scripts/test-android-build-env.py` for the build entry point's isolated regression checks.

## Android verification checkpoint

On 2026-11-11, implementation commit `18c2481` produced the debug APK and passed 143 tests (including 91 native storage cases) in the user's independent Termux checkout. The documented build.sh ran with SDK environment variables unset and no local.properties, plus a guard rejecting project/source roots outside that checkout. APK inspection found no document-editor/player application classes, Winamp archives or SF3 bank. The 11 build-environment regression checks also passed. Full matrix, source pins, packaged libraries and runtime limits are in the [fresh-checkout follow-up](docs/validation/fresh-checkout-build-repair.json).

The shared rendering follow-up at d4d2293 also passed all 143 app/native tests and 11 build-environment checks in the independent checkout. See [Media's theme-rendering guide](https://github.com/infiniforge/infinimedia/blob/main/docs/theme-rendering.md), the [historical suite audit](docs/architecture-audit.md) and [executed theme/build evidence](docs/validation/theme-rendering.json). Media owns the sole packaged Infinimedia Default theme; Folder has no player theme assets or Media application dependency.

SVG/SVGZ render as static artwork; experimental SVG color cycling has been removed. IFF cycling remains supported. Saved audio defaults now migrate to the separate Media app, and type-wide choices override older extension defaults. See [Media's theme-rendering guide](https://github.com/infiniforge/infinimedia/blob/main/docs/theme-rendering.md) and the [historical architecture audit](docs/architecture-audit.md) for ownership and revision-specific verification.

Current follow-up: independent Folder verification passed 146 app/native tests and 11 environment checks. The [static SVG/audio-default report](docs/static-svg-audio-defaults.md) records the corrections, all affected build results and Android runtime limits.

Current thumbnail/navigation follow-up: ORA, KRA, large SVGZ and PostScript/EPS identities retain content thumbnails; the image viewer follows displayed icon order. Folder passed 150 tests, and the Android probe rendered the four original test formats. [Corrections and verification](docs/thumbnail-order.md).

Audio identity/default follow-up: inconclusive audio probes now keep their extension identity, and installed Infinimedia receives local defaults for registered audio and playlist formats without requiring filter discovery. The [audio identity and association report](docs/audio-identity-defaults.md) records current test/build results and device limits.

Version 0.1.14 repairs native archive initialization, browsing of known wrappers
without a recognized signature and 7z entries lacking optional timestamps. See
[archive regression coverage and remaining device checks](docs/rar-arj-and-integrity.md#archive-browsing-repair-2026-12-02).

SFTP reads now reconnect after transport loss: sequential reads resume at the
last delivered byte and positional reads retry the same range, with bounded
attempts and file size/mtime checks. Writes remain unreplayed. See [the selector
storage boundary](docs/libinfiniselect.md#container-relay-0115) and
[executed validation](docs/storage-validation.md#selected-archives-and-sftp-read-recovery-0115).

Debug builds share [standard screenshot/log export actions](docs/debug-actions.md).

Version 0.1.18 pins Store's [remote connection keep-alives](docs/network-keepalive.md)
for SFTP, idle FTP/FTPS, SMB share access and WebDAV. Companion apps receive
this behavior through the installed Folder service and InfiniSelect.

Version 0.1.19 fixes [7z metadata browsing and decoder bookkeeping limits](docs/archive-decoder-memory.md), including archive reads requested by other apps through InfiniSelect.

Version 0.1.20 expands the bounded archive decoder allowance for 96/128 MiB dictionaries, fixes embedded long-press file targeting and menu anchors, and offers optional [background operation access](docs/embedded-browser-background.md).
