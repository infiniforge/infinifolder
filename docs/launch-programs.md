# InfiniLaunch Programs provider

InfiniFolder owns the shared `Internal storage/infini/launch/programs` tree
and exposes version 1 of `com.infinifolder.launch.PROGRAMS` through its
existing `content://com.infinifolder.selection` provider. It accepts this
method from the Android-verified `com.infinilaunch` caller. The method
requires Folder's local shared storage access and runs on a Binder worker.
The client calls it off the main thread.

| Operation | Request fields in addition to `version=1` and `operation` | Success result |
| --- | --- | --- |
| `directory` | Optional `category`, a path relative to Programs. | Authoritative `uri` string and resolved `category` if the requested directory exists. Otherwise returns the Programs root. |
| `dock` | None. | Authoritative URI of `infini/launch/dock`. |
| `workspace-preview` | `directory` currently displayed by the caller’s Programs widget. | Optional bitmap of the live embedded view. |
| `desktop` | None. | Active workspace name, layout, workspace names, and direct file launchers. |
| `desktop-entry-appearance` | Workspace `name`, direct-child `entry`, and requested `iconSize` in pixels. | The same resolved label, icon bitmap (bounded to 192 pixels per side for Binder transport), fallback glyph, MIME type, and directory flag used by InfiniFolder file cards. |
| `select-desktop`, `create-desktop` | Workspace `name`. | Selects or creates a workspace and returns the desktop listing. |
| `save-desktop` | Workspace `name`, previous `expected` settings, and replacement `layout` JSON. | Saves `.desktop.json` atomically when the previous file matches. |
| `open-desktop-entry` | Workspace `name` and optional direct-child `entry`. | Resolves an item for foreground opening. App links and pinned shortcuts start directly. Regular files are handed to their selected or matching viewer with a temporary read grant; supported InfiniPlay ROM formats go directly to Play. Folder-owned viewers launch directly as well. Desktop folders and directory shortcuts use Folder’s floating-container workflow. Omit the entry to browse the workspace in Folder. |
| `create-desktop-folder` | Workspace `name` and child `folder`. | Creates a real directory inside the workspace. |
| `transfer-desktop-entry` | Workspace `name`, source `entry`, optional direct-child `destination`, and `move` boolean, and optional `home-callback` Binder. | Returns an immutable, one-shot activity launch for Folder's transfer workflow. Omit the destination to choose one in Folder. |
| `drop-desktop-entry` | Workspace `name`, one-shot `drag` token, `expected` settings, projected `layout`, drop `column` and `row`, and optional `home-callback` Binder. | Returns a transfer activity launch, or `desktopChanged` for repositioning an item already in the workspace. |
| `register-drag-host` | Home's `lifetime` binder and optional `callback` Binder. | Registers the visible Home for Folder drag events. Omitting the callback clears that registration. |
| `route-drop` | Workspace `name` and desktop `entry` or one-shot `drag` token. Screen coordinates, optional embedded viewport coordinates, desktop-folder target or projected drop cell, and optional `home-callback` Binder. | For InfiniLaunch-routed drops, moves items between the Programs and desktop trees, creates a desktop link for outside sources, transfers to other Folder destinations, or updates a desktop placement. Ordinary InfiniFolder drag behavior is unchanged. |
| `remove-desktop-entry` | Workspace `name` and direct-child `entry`. | Moves the item out of the workspace into its recovery directory. |
| `pin-desktop-shortcut` | Android publisher `package`, `shortcutId`, `label`, and optional PNG `icon` in Base64. | Writes a real shortcut into the active workspace and returns its `workspace` and `pin` reference. |
| `remove-desktop-pin` | Workspace `name` and `pin` reference. | Rolls back the exact link when Android rejects the pin request. |
| `workspace` | None. | Legacy shared `layout` JSON string when the file exists. |
| `save-workspace` | Previous `expected` layout string or null for a new file, and replacement `layout` JSON. | Saves atomically if the previous file has not changed. |
| `open-selection` | `selection` is the granted URI from the embedded browser. | Returns an application package, an Android shortcut package and ID, or a one-shot activity `PendingIntent`. The visible launcher initiates opening. |
| `pin-shortcut` | Android publisher `package`, `shortcutId`, `label`, and optional PNG `icon` in Base64. | Creates a dock link and returns its opaque `pin` reference. |
| `remove-pin` | `pin` reference from the create call. | Rolls back the exact newly created link if the Android pin request fails. |
| `sync` | None. | No notice for a quiet pass, or `noticeId`, parallel `labels` and `folders` string lists with actual Programs or desktop locations, and `category` only when every reported app is in the same non-root Programs location. |
| `acknowledge` | `noticeId`. | Clears a matching pending notice. The same request can be repeated. |

The Home callback is a Binder handle, not a `ResultReceiver` Parcelable, so the
contract does not require either app to load the other app's classes. Its
interface descriptor is `com.infiniforge.launch.HomeCallbacks` and protocol
version is `1`. Transaction `FIRST_CALL_TRANSACTION` relays a drag event
(action, surface, screen/local coordinates, source token, and optional bitmap);
`FIRST_CALL_TRANSACTION + 1` asks Home to refresh its workspace and embedded
browsers. `register-drag-host` uses the `callback` Binder field. Transfer
requests use the optional `home-callback` Binder field for completion refresh.

Replies include `version=1`. Errors include `error`. The provider scopes
Programs operations to its shared Programs tree and desktop operations to real
directories under `infini/desktop`. The root and new category directories
must be real directories. Symbolic links are not followed during either scan.

Sync queries Android's current-profile package inventory and uses libinfinicore's
app URI and classification helpers. Existing app links count by package identity
anywhere in the Programs tree or under any desktop workspace. A pass preserves
their locations and creates only missing `.iflink` documents in the defined
Programs category. The pass adds a generated `.icon.png` in each visible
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

Embedded sessions for InfiniLaunch send the user's selected item back to the
launcher through libinfiniselect's existing callback. Folder verifies the URI
grant and resolves linked applications and pinned Android shortcuts. A pinned
shortcut link opened from Folder is sent to InfiniLaunch with the explicit
`com.infinilaunch.action.OPEN_PINNED_SHORTCUT` action. InfiniFolder validates
the URI against the matching `.iflink` in the desktop or dock tree before
InfiniLaunch invokes Android's shortcut host API. Folder returns a one-shot
activity launch for directory editing and floating-window requests. Desktop
files use a direct viewer route: saved Folder open choices take precedence,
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
labels, shortcut artwork, and directory icon rules. It keeps the last returned icon
while refreshing and retries transient appearance failures. Programs,
resource selection, and Browser View internals stay in Folder.

The dock uses real `.iflink` files. When Folder creates the directory it
resolves Android handlers for Phone, Browser, Email, Messages, and Camera.
Settings and InfiniFolder can fill unused slots. Existing entries and edits
are kept. Each real directory under `infini/desktop` contains a
`.desktop.json` settings file after it is opened. Home imports the legacy
`infini/launch/workspaces/layout.json` when its settings are missing.
The version-one `widgets` array can contain `programs`, `clock`, and
`app-widget` entries. Each item on the configurable `grid` has
`column`, `row`, `width`, and `height`. Android widget
bindings also have a `binding` ID and `provider`. Columns range from 3
through 12. Rows range from 1 through 128 and describe the reference grid
for saved widget positions. InfiniLaunch chooses the current row count from
the usable workspace's aspect ratio. The Programs widget can use one row
in a one-row grid. Files lacking an explicit grid keep the six-by-four layout
and Clock band on read and are mapped by InfiniLaunch in memory. The
optional `launchers` array associates a file name with a one-cell placement.
The workspace directory remains the source of truth for which files appear.
Folder enumerates up to 256 direct items per workspace and marks real folders
and directory shortcuts as drop targets. Desktop removal moves the direct
entry to `infini/launch/removed-desktop/<workspace>/`. If its name already
exists there, Folder puts the newly removed item in a separate subdirectory.
Shortcut targets are preserved. The item can be restored by moving it back.

A launcher drop between the Programs tree and the desktop tree always moves
the existing file. This applies in either direction and also applies to nested
folders under either tree. Discovery scans all workspace directories, so an
app link moved out of Programs remains a valid installed-app entry and is not
recreated in its old category.

A drop from another Folder location onto the desktop tree creates a durable
`.iflink` at the drop destination and keeps the source in place. Folder resolves
an existing link before creating the new link, so the desktop link points to
the original target and keeps the displayed label. This also applies when the
drop target is a desktop directory shown in Folder's embedded or floating
browser. Items dropped into other Folder destinations use Folder's existing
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
<folder version="1" layout="horizontal" visibleIcons="5" backgroundAlpha="0.20"/>
```

Folder reuses its file cards, icons, and link handling. The strip orders
visible entries by filename, hides the toolbar, and scrolls left to right.
Wider views fit more items. `visibleIcons` defaults to five and accepts
two through twelve. `backgroundAlpha` ranges from `0` (transparent)
through `1` (opaque). It applies only to the embedded pane and toolbar
backgrounds, including when `layout="vertical"` or no layout is specified.
The file is limited to 4 KiB. Missing, malformed, or unsupported settings use
the regular embedded layout. Launcher sessions default to a 20% theme tint
and other clients default to the theme background. InfiniLaunch applies
wallpaper blur behind its panes when Android supports it.

Folder creates this file for the launcher dock if missing. It upgrades
the earlier, byte-identical stock 70% template to 20% and preserves other
existing settings. InfiniLaunch dock taps open the item through Folder.
Hold an icon or use the empty strip button to edit the directory in the
full file manager.

Both apps must be installed for the cross-process workflow. Device acceptance
includes ordinary file and app link opening, edits through the full Folder
browser, package install and notification events, storage denial, and service
reconnection.
