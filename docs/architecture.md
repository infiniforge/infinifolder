# Infinifolder architecture and storage ownership

Infinifolder is an independent Android file manager and storage provider. It owns
its app UI, storage credentials, backend routing, file operations, and installed
provider service. It builds from this checkout and its pinned library closure;
No companion application is a Gradle dependency; source libraries are pinned independently.

## App modules and libraries

| Component | Ownership |
| --- | --- |
| `app` | File browser, app-owned settings, public Android intents/provider endpoints, and user interaction |
| `storage-engine` | Infinifolder-specific composition and integration of reusable storage APIs |
| `viewer-hex` | Infinifolder's hex/raw-media inspection UI |
| `libinfiniselect` | Public Android selection, grant, and content-source API used by this app and current clients |
| `libinfinistore` | Reusable storage routing and remote-source clients |
| `libinfinivault` | Reusable archive, disk-image, and filesystem operations |
| `libinfinicore` / `libinfinistream` | Public resource, provider, stream, and I/O contracts |
| `libinfinicanvas` / `libinfinimeta` | Reusable image and game-metadata processing |
| `libinfiniscribe` / `libinfinisound` / `libinfinivideo` | Reusable document, audio, and video APIs used where declared |
| `libinfiniui` | Shared Android UI and image presentation APIs |

Library source revisions and their transitive dependencies are pinned inside this
checkout. Shared libraries may retain `com.infinifolder.*` package names for
source/API compatibility; those names do not make the Infinifolder application a
runtime or build dependency of a consumer.

## Shared storage contract

`libinfiniselect` is the client-facing API. It preserves a resource's
`authoritativeUri` separately from the current Android `contentUri`, handles
Android grants, and can resolve supported authoritative locations through
Infinifolder's provider. Its paged directory-listing API lets InfiniMedia receive a
directory identity and enumerate supported media without Folder constructing a
playlist. Infinifolder remains the owner of remote/container schemes, credentials,
and backend implementation.

All nine buildable applications use `libinfiniselect`: Folder, Media, Scribe,
Infinikey, Canvas, Wave, Mesh, Launch and Play. The library owns selection,
source resolution, URI grants and save destinations, with SAF fallback only when
Folder is absent. Infinikey also publishes its app-owned layout/theme/model
DocumentsProvider; this server contract does not replace its selector client.
Launch uses Folder capabilities for Programs, dock and workspace directories and
reports unavailable features explicitly. Track, Skin and Step remain planned.

## Shared app data

The archive scratch cache uses `Internal storage/infini/folder/cache` when
InfiniFolder has shared-storage access. On first use, existing cache files in
the legacy `Internal storage/infinifolder/cache` directory are moved when
possible; conflicting files are left in the legacy directory rather than
overwritten. Without shared-storage access, app-private external/internal cache
locations use the same `infini/folder/cache` suffix and migrate their legacy
cache when present. The public Pinboard is stored at
`Internal storage/infini/folder/Pinboard`. On first board access, InfiniFolder
moves existing data from `infini/folder/Pin board` into `infini/folder/Pinboard`,
merging conflicts with migrated suffixes and never overwriting files. It also
merges data from the legacy public `InfiniFolder/` and `infinifolder/` roots
into `infini/folder/`; name conflicts receive a migrated suffix, never
replacing existing data. Unfinished-download discovery links and recent
external links remain in their library providers' app-private files
directories; they do not reference the legacy public Folder directory.
InfiniFolder owns this path policy and supplies the cache root to libinfinivault
through its callback.

## Android provider and resource lifetime

Infinifolder exposes the standard DocumentsProvider authority
`com.infinifolder.documents`, protected by Android document permissions and URI
grants. Its separate `com.infinifolder.selection` provider implements the
`libinfiniselect` resolution contract. Clients may keep an opaque authoritative
URI, but only the public library and Infinifolder interpret Folder-specific
locations; clients never read Folder-private files or credentials.

A relay `contentUri` is a temporary read-granted stream and is not a durable
identity. Clients retain the authoritative URI and request a fresh access URI
when needed. Standard SAF document/tree URIs remain valid according to their
actual persisted grants. Directory hints alone do not grant sibling access;
browsing requires an explicit tree grant. When opening a saved external SAF
folder link after its grant has been revoked or cleared, Folder launches Android's
folder picker to restore access and continues into the selected folder.

Seekable provider sources use proxy descriptors where supported; sequential
sources remain streams or reliable pipes. Errors and close operations cross the
provider boundary. Vault signals ongoing compressed-entry reads when data is available and retains bounded recently passed blocks so nearby backward seeks can reuse them. The 7z decoder opens the selected member by index and batches adjacent reads from remote archives. Consumers do not stage whole files to imitate seekability;
individual decoders may stage data when their own APIs require it.

## Companion app handoff

Infinifolder bundles its image and hex inspectors. It sends supported documents
to Infiniscribe and supported audio/video to Infinimedia through Android intents,
content URIs, and grants. Those apps own their viewer/player activities and
continue to work without Folder. See [companion application boundaries](viewer-modules.md),
[the libinfiniselect boundary](libinfiniselect.md), and the
[storage validation guide](storage-validation.md).


`libinfinemesh:mesh-android` contributes STL/G-code format and encoded PNG
thumbnail capabilities. `ResourceIconResolver` requests these via
`LibraryThumbnails` and provider-owned stream resources; `CompanionViewerDefaults`
routes supported models to the separately installed `com.infinimesh.MeshActivity`.
The direct handoff uses `FileSelectionRelayProvider` with read permission,
`ClipData`, name/MIME hints, and the authoritative source URI. Thumbnail generation
and companion selection never require an application project dependency.

## Directory Properties scan lifetime

The app-owned FolderPropertiesStats boundary calls libinfinicore's strict recursive
statistics API and returns complete, unavailable or cancelled outcomes. Provider
listing exceptions remain failure results in the Properties UI instead of escaping
an executor and terminating the process. Loading/partial listings cannot become
completed totals. A shared atomic dismissal flag and Activity/dialog checks guard
progress and completion. Storage library traversal and operation safety semantics
are unchanged. See [behavior and regression checks](directory-properties.md).

## Complete browser embedding

FolderBrowserController contains the existing working floating browser, moved
from FloatingContainerService without a second implementation. The service is
its floating-window host. EmbeddedBrowserSessions is its SurfaceControlViewHost
host, with separate owned sessions in Folder's process. Both use the same
breadcrumb trail, navigation, source/shortcut/archive handling, cards, gestures,
artwork and selection actions. Presentation classes remain app-owned; the partial
extraction into InfiniSelect was undone.

Folder, floating, and embedded presentations share the List, Grid, and Staggered
Icons view choice. Full-screen Folder keeps its own display setting; floating
Folder has a separate setting; embedded display settings are keyed by the verified
calling application so one host's layout changes do not alter another host or the
full-screen app. The staggered surface uses the existing sorted entries and
file cards. It offsets alternating rows by half a cell, reduces the shifted row's
capacity by one, and remeasures its columns when its host width changes. Folder's
large-directory virtualized surface uses the same row geometry so visible item
bounds remain the hit targets for selection and drag/drop. Each owning browser
stores the view choice; InfiniSelect remains a surface and command gateway. See
[browser view modes](navigation-menus-disk-usage.md#browser-view-modes).

The active breadcrumb also displays a small disk space profile when its provider
reports total and available capacity. MainActivity and FolderBrowserController
format the same `FileSystemInfo` values; the shared floating and embedded hosts
therefore keep the path and its capacity line together. The profile is loaded
asynchronously and is omitted when a backend does not report both values. See
[breadcrumb capacity behavior](breadcrumb-space-profile.md).

InfiniSelect is only a surface/command/result gateway. The selection provider
checks Binder caller identity and each opaque session's owning UID. Session
creation/commands run on Folder's UI thread; source operations and granted relay
registration use Folder's existing storage graph. Session lifetime is bounded by
explicit close, host Binder death and provider connection lifetime. There is no
overlay permission for embedded content. The floating service preserves its
existing overlay permission and window lifecycle. Hosted long-press menus stay
within the same Folder surface, avoiding an unrelated external popup window.
Touch targeting and menu placement use root-local view-tree coordinates; selection
holds retain their touch-down entry and suppress replaced cards. See
[embedded long presses and background access](embedded-browser-background.md).
See the pinned selector's [gateway API](../libraries/libinfiniselect/docs/embedded-browser.md).

Folder owns the opaque route/scroll snapshot used when Android re-creates the
surface after a game or background transition. The gateway carries that Bundle
without parsing it; Folder reuses SelectionBreadcrumbState validation and its
existing scroll restoration. Explicit open requests reset the prior snapshot.

Current Folder build and Android view-tree regression results are recorded in
[embedded browser and background access](embedded-browser-background.md).
The selector's EmbeddedBrowserDeviceTest was previously compiled but not executed
because no ADB device was attached. Cross-app rendering/input and lifecycle
acceptance remain pending on Android 11+ hardware with updated APKs installed;
Play records its own build and native-core validation in its repository.

## Physical USB storage

StorageRuntime registers a USB mass-storage backend that presents each attachment as a fixed-length BlockDevice. Vault uses the existing partition and filesystem readers over that device. The provider owns Android USB permission, exclusive interface claims, and the per-attachment write lock. In-place filesystem mutations are explicitly selected for physical media through Vault's direct-device source predicate; file-backed disk images keep the existing snapshot and publication paths. See [USB storage](usb-storage.md) for supported transport, access controls and limitations.
