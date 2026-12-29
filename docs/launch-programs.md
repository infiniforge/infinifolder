# InfiniLaunch Programs provider

InfiniFolder owns the shared `Internal storage/infini/launch/programs` tree
and exposes version 2 of `com.infinifolder.launch.PROGRAMS` through its
existing `content://com.infinifolder.selection` provider. It accepts this
method from the Android-verified `com.infinilaunch` caller. The method
requires Folder's local shared storage access and runs on a Binder worker.
The client calls it off the main thread.

| Operation | Request fields in addition to `version=2` and `operation` | Success result |
| --- | --- | --- |
| `notification-badges` | Optional `enabled` boolean. Omit it to query. | `enabled` and `permissionGranted` booleans. Enabling from InfiniLaunch opts in both InfiniLaunch and ordinary InfiniFolder browser surfaces; disabling does the same. The default is false. Android notification access is granted separately by the user. |
| `directory` | Optional `category`, a path relative to Programs. | Authoritative `uri` string and resolved `category` if the requested directory exists. Otherwise returns the Programs root. |
| `dock` | None. | Authoritative URI, current `.folder.xml`, height, DP slot width, calculated visible-slot count, background opacity/color, and border opacity/width/color. Visible children are kept in numbered filename order (`01.iflink`, `02.iflink`, etc.); `.iflink` display names and icons continue to come from link metadata. |
| `save-dock-settings` | Previous `expected` `.folder.xml`, `heightDp` (56–200), `slotWidthDp` (32–192), `backgroundAlpha` (0–100 percent), optional supported `backgroundColor`, and border alpha, width (0–8 dp), and color. | Updates `.folder.xml` atomically if the previous file still matches and returns the saved dock presentation. Visible-slot capacity is derived from the DP slot width and available screen width. Unknown attributes are preserved. |
| `remove-dock-entry` | Direct item `uri` from the dock. | Moves the item to `infini/launch/removed-dock/` for recovery and compacts the remaining numeric order. |
| `move-dock-entry` | Direct item `uri` and `direction` (`-1` earlier, `1` later). | Reorders the item by renaming numbered children and returns `changed`; attempts beyond either end leave the order unchanged. |
| `workspace-preview` | `directory` currently displayed by the caller’s Folder widget. | Optional bitmap of the live embedded view. |
| `desktop` | None. | Active workspace name, authoritative `directoryUri`, layout, workspace names, and direct file launchers. Each app link entry also reports `missingProgram` from Folder’s installed-package inventory. |
| `desktop-notification-counts` | Workspace `name`. | Parallel `entries` string list of direct child names and `counts` integer array with current notification counts. |
| `desktop-entry-appearance` | Workspace `name`, direct-child `entry`, requested `iconSize` in pixels, and optional `searchHigherAuthority` boolean. | The same resolved label, icon bitmap (bounded to 192 pixels per side for Binder transport), fallback glyph, MIME type, directory flag and `notificationCount` integer used by InfiniFolder file cards. When requested, Folder rechecks icon sources while retaining authority metadata and preventing weaker replacements. |
| `change-icon` | Either a direct managed item `uri`, or a workspace `name` and direct-child `entry`. | Returns a one-shot Folder activity launch for the matching custom icon picker. The launcher uses this for Dock and workspace long-press menus. |
| `select-desktop`, `create-desktop` | Workspace `name`. | Selects or creates a workspace and returns the desktop listing. |
| `save-desktop` | Workspace `name`, previous `expected` settings, and replacement `layout` JSON. | Saves `.desktop.json` atomically when the previous file matches. Widget and launcher bounds are corrected to fit the grid before saving; placements may overlap. Optional `layerOrder` and top-level `folderUri` are preserved as InfiniLaunch-owned values. The normalized layout is returned to Home. |
| `open-desktop-entry` | Workspace `name` and optional direct-child `entry`. | Resolves an item for foreground opening. App links launch their package entry point. The InfiniFolder app link opens Virtual root in a floating window. Regular files are handed to their selected or matching viewer with a temporary read grant; supported InfiniPlay ROM formats go directly to Play. Folder-owned viewers launch directly as well. Desktop folders and directory shortcuts use Folder’s floating-container workflow. Omit the entry to open the workspace in a floating window. |
| `create-desktop-folder` | Workspace `name` and child `folder`. | Creates a real directory inside the workspace. |
| `create-desktop-link` | Workspace `name` and an item `uri`. | Creates a desktop `.iflink` to that item without moving it; an existing link to the same target is reused. |
| `transfer-desktop-entry` | Workspace `name`, source `entry`, optional direct-child `destination`, and `move` boolean, and optional `home-callback` Binder. | Returns an immutable, one-shot activity launch for Folder's transfer workflow. Omit the destination to choose one in Folder. |
| `drop-desktop-entry` | Workspace `name`, one-shot `drag` token, `expected` settings, projected `layout`, drop `column` and `row`, and optional `home-callback` Binder. | Returns a transfer activity launch, or `desktopChanged` for repositioning an item already in the workspace. |
| `register-drag-host` | Home's `lifetime` binder and optional `callback` Binder. | Registers the visible Home for Folder drag events and live updates from the selected workspace directory. Omitting the callback clears that registration and stops the directory watch. |
| `route-drop` | Workspace `name` and desktop `entry` or one-shot `drag` token. Screen coordinates, optional embedded viewport coordinates, dock/embedded-folder/desktop target or projected drop cell (`column`, `row`, with optional `columnOffsetHalf` and `rowOffsetHalf`), optional `createDockShortcutForNonLinks` boolean, and optional `home-callback` Binder. | For InfiniLaunch-routed drops, moves existing links between the Programs, dock, and desktop trees without a confirmation prompt. When the explicit dock flag is true, dropping an ordinary file or folder on the dock creates a dock `.iflink` and leaves the source in place. Dropping an ordinary item onto the desktop creates a desktop link. Desktop drop placement accepts signed edge-anchored coordinates and half-cell offsets for launcher links, matching the workspace editor. Other Folder destinations retain Folder's transfer behavior. Dock links are inserted at the pointer position and the horizontal strip animates and refreshes. Ordinary InfiniFolder drag behavior is unchanged. |
| `dock-drop-preview` | `active`, current `screenX`/`screenY`, and (while active) dock-local `localX`/`localY`. | Updates the insertion-gap preview in the embedded dock surface only. It changes no files. InfiniLaunch clears it when the drag leaves the dock or ends. The standalone InfiniFolder Pinboard remains a separate interface and retains its own insertion feedback. |
| `remove-desktop-entry` | Workspace `name` and direct-child `entry`. | Moves the item out of the workspace into its recovery directory. |
| `pin-desktop-shortcut` | Android publisher `package`, `label`, and optional PNG `icon` in Base64. | Writes an `.iflink` whose target is the authoritative `apps://package/<package>` URI and returns its `workspace`, `entry`, and `targetUri`. It does not store an Android shortcut ID. |
| `pin-folder-shortcut` | InfiniFolder publisher `package`, Folder document `source` from the Android shortcut extras, `label`, and optional Base64 PNG `icon`. | Resolves the document reference and writes a real `.iflink` with the authoritative destination to the active desktop. Returns `workspace`, `entry`, and `targetUri`. |
| `remove-desktop-pin` | Workspace `name`, direct-child `entry`, and `targetUri`. | Removes that exact managed link when Android rejects the pin request. |
| `workspace` | None. | Legacy shared `layout` JSON string when the file exists. |
| `save-workspace` | Previous `expected` layout string or null for a new file, and replacement `layout` JSON. | Saves atomically if the previous file has not changed, with the same overlap acceptance and bounds correction as `save-desktop`; returns the normalized layout. |
| `open-selection` | `selection` is the granted URI from the embedded browser. | Returns an application package or a one-shot activity `PendingIntent`. The visible launcher initiates opening. |
| `pin-shortcut` | Android publisher `package`, `label`, and optional PNG `icon` in Base64. | Creates a dock `.iflink` to `apps://package/<package>` and returns its direct `entry` and `targetUri`. |
| `remove-pin` | Direct `entry` and `targetUri` from the create call. | Rolls back that exact newly created link if the Android pin request fails. |
| `sync` | None. | No notice for a quiet pass, or `noticeId`, parallel `labels` and `folders` string lists with actual Programs or desktop locations, and `category` only when every reported app is in the same non-root Programs location. |
| `acknowledge` | `noticeId`. | Clears a matching pending notice. The same request can be repeated. |

Workspace coordinates and sizes use slot units. Negative positions count back
from the right or bottom edge. Fractional values and the `columnOffsetSlots`,
`rowOffsetSlots`, `widthOffsetSlots`, and `heightOffsetSlots` fields represent
fractions of a slot; the older half-cell position fields remain accepted.
Screen-relative `*ScreenFraction` markers are ignored. Width and height are
clamped to at least half a slot, and to the grid bounds. InfiniFolder moves
out-of-bounds positions onto the nearest edge and reduces oversized spans before
the corrected layout is saved.

Workspace layout JSON may include an optional top-level `layerOrder` array.
InfiniFolder stores it unchanged and does not interpret it. InfiniLaunch lists
records from back to front using `{"type":"programs"}`, `{"type":"clock"}`,
`{"type":"app-widget","binding":N}`, or
`{"type":"launcher","file":"name"}`. Missing records default to the
remaining items in layout order for older documents.

The Home callback is a Binder handle, not a `ResultReceiver` Parcelable, so the
contract does not require either app to load the other app's classes. Its
interface descriptor is `com.infiniforge.launch.HomeCallbacks` and protocol
version is `1`. Transaction `FIRST_CALL_TRANSACTION` relays a drag event
(action, surface, screen/local coordinates, source token, and optional bitmap);
`FIRST_CALL_TRANSACTION + 1` asks Home to refresh its workspace and embedded
browsers. `FIRST_CALL_TRANSACTION + 2` asks Home to add the supplied item URI
to the active desktop; Home creates the link and refreshes its visible workspace.
`FIRST_CALL_TRANSACTION + 3` tells Home to refresh the desktop notification
badges through `desktop-notification-counts`. The embedded Folder views
update their own badges directly.
`register-drag-host` uses the `callback` Binder field. Transfer requests use the
optional `home-callback` Binder field for completion refresh.

Replies include `version=2`. Errors include `error`. The provider scopes
Programs operations to its shared Programs tree and desktop operations to real
directories under `infini/launch/desktop`. The root and new category directories
must be real directories. Symbolic links are not followed during either scan.

Sync queries Android's current-profile package inventory and uses libinfinicore's
app URI and classification helpers. User-installed packages qualify even without
a launcher activity. Packages marked `FLAG_SYSTEM` or `FLAG_UPDATED_SYSTEM_APP`
qualify when they have an enabled, exported `MAIN`/`LAUNCHER` activity.
New links use the app's category. Unclassified preinstalled apps go in System
and unclassified user-installed apps go in Other.
Install notices cover user-installed packages. Existing app links count by
package identity anywhere in Programs or under any desktop workspace. Sync
preserves those locations and creates missing `.iflink` documents in the
defined Programs category.
The pass adds a generated `.icon.png` in each visible
top-level category and each nested category containing an installed app link
when no `.icon.*` entry is present. The combined scan is bounded to 100,000
entries and 128 directory levels. Observed modifications during scanning cause
a retryable failure.
A concurrent change from another file manager is not a transactional snapshot.
The scan and checkpoint operations serialize with each other. Workspace reads
and saves have their own lock so they can proceed during a scan. An open
launcher directory observes local file changes and updates the visible
listing between touches. A tap can resolve while that listing refreshes.

The Programs method owns the versioned checkpoint at
`infini/launch/state/install-sync.json`. The shared file records the cutoff of
the last complete pass and an optional pending notice ID and package identities.
A fresh baseline is silent. Pending packages are matched against the current
inventory and their current link locations after a retry. Corrupt checkpoint
data is surfaced to the caller. The service does not overwrite it with a new
baseline. The launcher owns Android notification permission and posting.

Add to desktop writes a regular `.iflink` with the resolved item's authoritative
URI and directory type. Local folders, mounted container folders, and named
browser locations keep their destination when a shortcut is opened. Desktop
and dock folder shortcuts open a floating browser at the destination. The
InfiniFolder app link opens a floating Virtual root. If overlay access is
missing, the launcher prompts for permission. The
embedded Programs browser also opens folder shortcuts in a floating browser.
Tapping an ordinary directory in an embedded browser navigates within that
browser.

Expand opens the current folder in the full InfiniFolder browser. The full
browser builds the breadcrumb trail from that folder and gives the explicit
destination priority over its previous location.

Embedded sessions for InfiniLaunch send the user's selected item back to the
launcher through libinfiniselect's existing callback. Folder verifies the URI
grant and resolves `.iflink` documents to their stored target URIs. A pinned
Android shortcut request from InfiniFolder carries a stable Folder document
reference in the `com.infinifolder.shortcut.SOURCE` shortcut extra. InfiniLaunch
uses it only for the Android-verified InfiniFolder publisher. Folder resolves
the reference to the authoritative target when writing the desktop link.
Other Android shortcut publishers produce app links with the direct
`apps://package/<package>` target. Opening one of those links launches the
package entry point. Desktop entries from older builds that used the generated
**Internal shared storage (com.infinifolder)** app-link name and label open the
storage root through the same floating-window route as other folder links.
Folder returns a one-shot activity launch for directory editing and
floating-window requests. Desktop files use a direct viewer route: saved Folder open choices take precedence,
InfiniPlay's supported ROM formats target its exported `ACTION_VIEW` activity,
companion defaults receive read-granted relay URIs, and Folder-owned viewers
launch without opening the browser first. Folder-owned viewers take precedence
over unrelated Android handlers unless the user saved an external choice. Other
Android handlers are offered through their exported `ACTION_VIEW` components. In the
launcher Programs widget, an opt-in `workspace_edit` file action
also lets a hold and release open the widget editor, including on blank
parts of the directory. Holding an entry and dragging starts a file transfer.
The widget orders visible entries alphabetically by their
labels, resolving shortcut names on the listing worker. The launcher edits its own workspace. Other clients keep
their picker callbacks. Desktop launcher tiles request their resolved appearance
through `desktop-entry-appearance`; Folder resolves it with the same
`ResourceIconResolver` used by its file browser, including icon themes, shortcut
labels, shortcut artwork, and directory icon rules. Long-press actions in the
embedded Programs browser stay in that surface for removal confirmation and
expose Change icon; workspace and Dock menus use Folder’s `change-icon`
operation for the same icon picker. Embedded and floating entry menus also offer
**Queue in InfiniMedia** for audio files when that companion app is installed.
It keeps the last returned icon
while refreshing and retries transient appearance failures. Programs,
resource selection, and Browser View internals stay in Folder.

While InfiniLaunch is active, Folder watches the selected desktop directory and
notifies Home after direct entries are added, edited, moved, or removed. An
appearance request may set `searchHigherAuthority` to ask Folder to recheck icon
sources without clearing cached art; an existing stronger source remains the
winner unless the resolver finds a higher-authority replacement.

The Programs root gets `sortBy="name"` in `.folder.xml` so its launcher list
stays alphabetical. Floating and embedded windows otherwise inherit InfiniFolder's
app defaults. A per-directory `.folder.xml` can override individual properties.
InfiniFolder's
**Floating and embedded defaults** setting changes the app-wide appearance and
sort defaults. The sort fields include alphabetical, size, last used, MIME type,
and modified time, with each available in either order. The full-screen browser
uses the same sort default.

The dock's `.folder.xml` includes `borderColor`, `borderAlpha`, and
`borderWidthDp` alongside `backgroundColor` and `backgroundAlpha`; the dock
settings dialog edits all five appearance values. The dock defaults to Plum
(`#FF42243D`) at 30% opacity and 100 dp high, with a 50% alpha pale-blue 1 dp
outline.

The dock uses real `.iflink` files. When Folder creates the directory it
resolves Android handlers for Phone, Browser, Email, Messages, and Camera.
Settings and InfiniFolder can fill unused slots. Existing entries and edits
are kept. Workspace directories now live under `infini/launch/desktop`. On first access, the broker
moves a legacy `infini/desktop` tree into the new location. If a workspace name already
exists at the new location, the old workspace is preserved under a unique imported name.
Each real directory under `infini/launch/desktop` contains a
`.desktop.json` settings file after it is opened. Home imports the legacy
`infini/launch/workspaces/layout.json` when its settings are missing.
The version-one `widgets` array can contain `programs`, `clock`, and
`app-widget` entries. Each item on the configurable `grid` has
`column`, `row`, `width`, and `height`. Android widget
bindings also have a `binding` ID and `provider`. Grid dimensions are positive
integers with no app-defined minimum or maximum; item spans adapt to the grid. InfiniLaunch chooses the current row count from
the usable workspace's aspect ratio. The Programs widget can use one row
in a one-row grid. Files lacking an explicit grid keep the six-by-four layout
and Clock band on read and are mapped by InfiniLaunch in memory. The
optional `launchers` array associates a file name with a one-cell placement.
The workspace directory remains the source of truth for which files appear.
Out-of-bounds widget and launcher coordinates and spans are fitted to the grid
when saved; a slight overshoot does not block the edit with an error prompt.
Folder enumerates up to 256 direct items per workspace and marks real folders
and directory shortcuts as drop targets. Desktop removal moves the direct
entry to `infini/launch/removed-desktop/<workspace>/`. If its name already
exists there, Folder puts the newly removed item in a separate subdirectory.
Shortcut targets are preserved. The item can be restored by moving it back.

A launcher drop between the Programs tree, dock, and desktop tree always moves
the existing file without a confirmation prompt. This applies in either
direction and also applies to nested folders under those trees. Moving an item
to the dock inserts it at the pointer position in numbered order; moving one
out compacts the remaining order. Discovery scans all workspace directories, so an app link moved out of
Programs remains a valid installed-app entry and is not recreated in its old
category.

A drop from another Folder location onto the desktop tree creates a durable
`.iflink` at the drop destination and keeps the source in place. Its desktop
placement can use half-cell offsets, the same as launcher links moved in the
workspace editor. When the source is already a link, Folder copies its stored
authoritative target URI into the new link and keeps the displayed label. This
also applies when the drop target is a desktop directory shown in Folder's
embedded or floating browser. Items dropped into other Folder destinations use Folder's existing
confirmation, capability checks, and transfer engine; its dialogs appear over
Home in a short-lived translucent activity. Folder relays drag coordinates and
a short-lived source token, and the launcher broker selects move or link based
on whether both paths belong to its Programs or desktop trees. Desktop workspaces
and their direct folders are available under **Common locations** in the picker.

A workspace with Programs and an explicitly positioned file can use this
configuration. Coordinates are zero-based. A file with no saved position is
placed in the next free cell.

```json
{
  "version": 1,
  "grid": { "columns": 6, "rows": 11 },
  "widgets": [
    { "type": "programs", "column": 3, "row": 8, "width": 3, "height": 3 }
  ],
  "launchers": [
    { "file": "Notes.txt", "column": 0, "row": 0, "width": 1, "height": 1 }
  ]
}
```

## Embedded horizontal directory strips

An embedded directory can opt into a horizontal strip with a regular UTF-8
`.folder.xml` file.

```xml
<folder version="1" layout="horizontal" slotWidthDp="72" dockHeightDp="100" backgroundColor="#FF42243D" backgroundAlpha="0.30" animateMoves="true"/>
```

Folder reuses its file cards, icons, and link handling. The strip orders
visible entries by filename, hides the toolbar, and scrolls left to right.
Wider views fit more items. For the launcher dock, `slotWidthDp` (32–192 dp,
default 72 dp) sets the horizontal slot guide; Folder derives the number of
visible slots from the available width when the view resizes or rotates. Earlier
launcher `visibleIcons` values are migrated to the DP guide. Other embedded
strips may omit `slotWidthDp` and use `visibleIcons="auto"` to size from the
available width and dock height, or use a fixed `visibleIcons` value from 1
through 64. For the launcher dock, `dockHeightDp` ranges from 56 to 200 dp and
sizes the host band and file cards; new docks default to 100 dp.
New docks use Plum (`#FF42243D`) with 30% opacity. `backgroundColor` accepts a
supported Android color value; omit it to use the active theme. `backgroundAlpha`
ranges from `0` (transparent) through `1` (opaque). It applies to the embedded
pane and toolbar backgrounds, including when `layout="vertical"` or no layout
is specified.
`animateMoves="true"` enables short horizontal-strip transitions so dock items
shift to make room on insertion or reorder. During an InfiniLaunch drag over the
dock, the dock-only `dock-drop-preview` operation shows a temporary insertion
gap; it is cleared when the pointer leaves or the drag ends. The regular
InfiniFolder Pinboard is a separate interface with its own animated insertion
feedback.
The file is limited to 4 KiB. Missing, malformed, or unsupported settings use
the regular embedded layout. Launcher sessions default to a 20% theme tint
and other clients default to the theme background. InfiniLaunch applies
wallpaper blur behind its panes when Android supports it.

Folder creates this file for the launcher dock if missing. It upgrades only
exact stock templates from earlier versions to the new presentation and keeps
custom settings. InfiniLaunch launches app links from Home; Android shortcut pin
requests are stored as direct app package links. Other dock items use Folder's
open behavior. Long-pressing a dock item in
InfiniLaunch opens a centered settings dialog for its height, background color
and opacity, and shows calculated icon capacity, with actions to remove the
selected item or move it earlier or later. The count follows the available
width and dock height; Folder itself keeps its regular item handling for other
clients.

Both apps must be installed for the cross-process workflow. Device acceptance
includes ordinary file and app link opening, edits through the full Folder
browser, package install and notification events, storage denial, and service
reconnection.

New dock presentation files include `directoryIcons="category"`. Exact unmodified
older stock templates migrate to this default; customized presentation files and
explicit folder/category choices are preserved. Folder shortcuts in the dock use
this containing-directory setting and keep the destination's identity when their
icons are restored from cache.

Dock entries omit shortcut/link badges. The Pinboard strip and Pinboard
listing do the same; ordinary file listings retain link badges. Other badges
(connection, permissions, hidden/deleted state and app counts) keep their
existing behavior. This changes presentation only, not link files or opening.

## Application notification badges

Folder exposes the same active notification counts in its full, floating and
embedded browser cards. The regular Folder feature is off by default and can be enabled or disabled in
**Settings → Application notification badges**. InfiniLaunch enables the shared
Folder and launcher badge features through the verified Programs operation, so
counts appear in ordinary Folder directories as well as its embedded launcher
surfaces. Both features require the user to grant InfiniFolder
notification access in Android Settings. Access can be removed at any time.

Each application `.iflink` in shared local storage shows its active Android
notification count. When an app attaches a message or inbox total to a
notification, Folder uses that total; otherwise it counts one per eligible
notification. A group summary is counted only when it has no badge-eligible
child notifications. Apps that do not publish an unread total through Android
notifications cannot expose their private in-app unread count here.
The count disappears when no notifications remain. Local directory badges
add the counts of distinct applications represented by `.iflink` files in
that directory and its real subdirectories. Directory links and symbolic links
are not traversed, so duplicates and loops cannot inflate the total. Remote
and SAF directory scans are outside this implementation. A directory whose
scan is incomplete does not display a partial total. Scans run on background
workers, have entry and depth limits, and are cancelled when cards leave the
browser. No notification text or contents are read by the presentation or
stored. Notification events update the live card overlays and request Home
badge-only refresh through the verified Home callback for desktop presentation.
