# Navigation, menus, selection and disk usage

> Repository layout updated 2026-11-11. Old host/module paths, build commands and
> test totals below record their original revision. For current owners and commands,
> use the [Android build guide](android-builds.md), [architecture](architecture.md)
> and [executed separation audit](architecture-audit.md).

> [Current architecture](architecture.md) and [runtime discovery](runtime-capabilities.md) describe implemented ownership. [Migration checkpoints](infinistream-migration.md) retain dated evidence; format and data-safety limits still apply.

Updated 2026-11-04. See [current status](project-status.md) for acceptance distinctions.

## Browser view modes

In the main Folder view, the toolbar view button cycles through List, Grid, and
Staggered Icons. **View → Layout** selects a named mode directly. The choice is
saved in the browser preferences. Switching modes keeps the current directory,
selection, and sort order.

Floating windows use the view button beside the breadcrumb trail to cycle the
same three modes. They save the choice in floating-window preferences. If a
floating request hides breadcrumbs, the toolbar keeps the view button available.
Existing `preferredViewMode` requests still initialize List or Grid; the user can
switch to Staggered Icons in the browser.

Embedded views use the same FolderBrowserController surface and the same view
button in its title bar. The choice persists with the floating browser setting.
When an embedded host disables breadcrumbs, Folder hides the breadcrumb and
open-in-Folder controls while keeping the view button visible. Clients do not
draw or manage file cards. Existing `preferredViewMode` initializes List or Grid;
the hosted browser can switch among all three modes.

List retains its detail rows. Grid retains its regular square-cell icon layout.
Staggered Icons keeps those icon cards, sizes, labels, highlights, selection and
file actions, and offsets alternating rows by half a cell. Shifted rows hold one
fewer item, leaving a half-cell margin at the far edge; a one-column layout turns
the offset off so narrow hosts never clip icons or scroll horizontally. Items
keep the existing sorted order from left to right and top to bottom. Staggered
rows use a tighter vertical stride than Grid, and each host recomputes columns
from its measured width, including floating resize and embedded host relayout.
Staggered keeps Grid's icon spacing and sizes each filename label to the width
between icon centers, minus a small margin. This does not change icon positions
or the number of icons per row. Names that are only a few pixels wider than
their ellipsized form are shown in full.
Vertical scrolling and directory scroll restoration remain active. Filenames
keep Grid's single-line ellipsis behavior.

Floating single-file selection also retains its validated `OpenRequest.fileActions`
labels/IDs. Long-pressing a file displays them and returns a normal granted
selection plus the chosen action ID; the calling app performs the action.
InfiniFolder contains no InfiniPlay Favorites logic.

## Menus and navigation

Hamburger and overflow open the same nested File/Edit/View/Select/Settings menu, with right-aligned submenu triangles. The Tree/Files toolbar label switches panes. File → New contains folder, link, external storage connection links and supported document/archive templates. Link creation offers a protocol dropdown for custom URI, SFTP/SSH, SMB/Samba, WebDAV and FTP/FTPS, with saved-connection selection or the matching setup form. The same choices are available when adding container links at Virtual root. Unsupported archive writers are disabled explicitly. View → Layout selects List, Grid, or Staggered Icons; View also exposes hidden files, sorting and themes. Settings includes default viewers/apps and floating/embedded appearance and sorting defaults; Select offers mode and wildcard/regex matching in the current folder. Sort supports alphabetical name, MIME type, size, modified time, and last used in both directions. See [window presentation defaults](window-presentation.md).

Persistent half-size pins sit between toolbar and breadcrumbs; the row disappears when empty except during a drag. Pin to top/Unpin are long-press actions. Empty pin-board space creates a link; dropping onto a pinned container copies into its destination. Other breadcrumbs, containers and visible tree nodes accept transfers and linger navigation. The navigation tree has no long-press actions and uses the common theme without a separate green tint.

The pin-board strip and the full breadcrumb box use the theme's alternate
background (10% toward white on dark backgrounds, toward black on light ones).
The file icon/list area keeps the normal theme background. Long-press file,
folder, pin and selection menus have a leading emoji/symbol column; nested browser
menus use the same action icons. A readable `.iflink` also offers **Open link file in
InfiniScribe** when Scribe is installed. This sends the link document itself as plain
text, without following its target. Connection/location and disk-usage context menus
include icons too. Labels/indexes still identify the original actions, independently
of the decorative icon. Screen readers receive the action label once.

Hold countdown covers the icon; release after the hold opens the menu, movement begins drag. Selected sets drag together. Same-device drops move, cross/unknown-device drops copy. Source-self drops open the menu. Tree/file edges autoscroll and tree linger expands paths. Latest drops, autoscroll and pane switching are user-confirmed; broader backend/orientation checks remain.

Drag hover now waits **2.1 seconds** before opening a container (previously 700 ms),
and **1.95 seconds** before expanding a tree node (previously 650 ms). Moving away
cancels the pending action. Pin-board drops still do not navigate on hover.

## Virtual-root shortcut actions

Built-in and discovered location tiles have long-press **Open**, **Pin to top**/
**Unpin**, and **Delete link** actions. Existing connection/source actions remain
under **More options…**. Pinning browser pages uses a normal public `.iflink` with
an `infinifolder-location://<key>` target. `BrowserLocations` identifies built-in
pages; their existing browser controllers perform navigation, without pretending
these pages are readable storage backends. Storage permissions are checked by the
normal navigation flow. Unknown page targets show an error.

Built-in shortcut deletion hides the tile and its Virtual-root tree entry without
removing storage, credentials or pinned copies. **View → Restore Virtual root
shortcuts** restores these hidden tiles. Stored user `.iflink` items retain the
existing file menu; **Delete link** deletes that link file after confirmation,
leaving its target intact. Pin-board `.iflink` menus expose Delete link too.

Root tiles, tree entries, pinned page links and launcher links use the shared
icon resolver and theme logical keys. Stored root links supply their actual link
entry to tree icon resolution, preserving embedded/URI overrides. The Pin board
page retains directory-cover resolution. Page links opened from the launcher use
the full browser; actual storage containers retain floating-window behavior.

Build evidence for these changes and startup freeze diagnostics:
`build/docs-audit/virtual-root-pin-repair-build.log`; the app and combined
standalone-host debug build command passed. Documentation link checks found no
missing files or anchors. No automated tests were added
or run. Root long-press actions, hide/restore, pin navigation, theme consistency,
launcher routing and hover timing remain unverified on-device.

### Reported startup freeze/crash

The owner reports a freeze followed by a crash after build `d5b9d4b`. The latest
available exported fatal log (`infinifolder-crash-20261104-213324-073.log`) predates
that build; it does not establish the cause of this failure. No ADB device is
connected, and app-private current diagnostics cannot be read from this workspace.
The crash is **not yet diagnosed or confirmed fixed**.

The existing UI monitor missed pre-resume startup work. It now covers application
and activity startup as well as resumed screens. Debug builds capture bounded,
sanitized thread stacks after a sustained UI stall and export
`infinifolder-stall-<timestamp>.log` to the already configured debug folder, without
waiting for the debug button. This exports logs only. Private pending evidence is
retained if export cannot complete and retried on the next launch. Release builds
do not perform this automatic stall export. Actual freeze capture/export and the
reported crash still require device evidence.

Startup recovery also covers exceptions and linkage failures during application
initialization: these are saved before opening the lightweight recovery screen,
without deleting settings or user files. The fatal handler is installed before
diagnostic initialization. Transparent dispatch activities no longer mark startup
successful; readiness is recorded after a content activity's full resume callback.
This repairs gaps in error reporting, not the still-unidentified underlying crash.
Missing bundled-theme installations are created from APK assets; absent pin-board
directories and legacy preferences already have creation/migration paths. No
manual copying of those files is required when upgrading. A current recovery
report is still needed to establish whether a particular saved file is involved.

Recovery-build evidence: `gradle :app:assembleDebug :viewer-host:assembleDebug
--offline --console=plain` (`build/docs-audit/startup-recovery-build.log`). Android
ART verification compilation of the preceding APK completed without reported
verifier errors; this does not exercise application initialization or UI startup.
Documentation link checks passed (133 files, 632 links). No automated tests were
added or run for this change; device startup/recovery checks remain pending.

The owner reports that `41b04e6` still opens neither the browser nor the recovery
screen, including after force stop/relaunch. The installed APK matches that build;
Android resolves the launcher to `HomeItemActivity`. Available storage was 6.7 GiB.
Shell launch/crash-history commands are denied by Android permissions. These checks
do not identify the underlying failure.

Debug builds on Android 11+ now expose **InfiniFolder startup report**, an additional
launcher entry in the separate `:startup_report` process. Application initialization
returns before normal diagnostics, storage, operation restoration, themes or
decoders run there. Its native Android screen reads this package's retained
[Android exit records](https://developer.android.com/reference/android/app/ActivityManager#getHistoricalProcessExitReasons(java.lang.String,int,int)),
the saved Java startup error, pending stall report and session-log tail. It labels
exit reasons/timestamps, including force stops, to distinguish current evidence
from older crashes. **Copy report** has an explicit clipboard bound; **Save report**
exports the complete collected report using Android's document picker. Android
12+ native tombstones can be saved as binary protobuf; missing/expired traces or
export failures are reported. Retained OS history may be incomplete. The reporter
uses framework APIs and its own diagnostic files, without constructing the browser
or library graph; default-process content providers are not started in its process.

Build command: `gradle :app:assembleDebug :viewer-host:assembleDebug --offline
--console=plain`; evidence: `build/docs-audit/isolated-startup-report-build.log`.
No automated tests were added or run. Opening the isolated reporter and obtaining
current evidence still require a device check; the reported startup failure is
**not confirmed fixed**. Existing settings and user files are retained.

The owner subsequently reports that the direct launch froze for a while and then
started working. Treat that observed launch as a startup delay, not a confirmed
fatal exception. `infinifolder-startup-report.log` captured at 17:37 CST contains
no saved startup exception/stall, older low-memory/update exits, and a session-log
tail last modified at 17:05 CST; it does not measure this later successful launch.
A refreshed report is requested before attributing the full delay to a component.
The root report artifact demonstrates that the isolated reporter and text export
worked on the owner's Android SDK 37 device; Copy and native-trace export remain
unverified.

One confirmed synchronous path is now removed: `MainActivity.onResume` checked the
icon registry revision, potentially loading/migrating its JSON and hashing the
runtime capability catalog, before returning to Android. That check now uses the
existing artwork executor. Registry changes still invalidate artwork and redraw
list/grid, tree and pins on the UI thread; stale activity/resume results are ignored.
Pin-board construction now captures a metadata-reader callback without eagerly
constructing the icon resolver. Forward-only shortcut activities return from
`onResume` before accessing browser fields they never initialized. Diagnostic
`browser.icon-registry.checked` events record worker elapsed time.

Build evidence: `build/docs-audit/startup-icon-registry-build.log`, using the app
and standalone-host debug build command above. No automated tests were added or
run. Startup time, responsiveness, resumed registry/theme edits and shortcut
forwarding still require device verification; this is not a measured complete
resolution of the startup delay.

The owner then supplied `infinifolder-startup-report.log (2)` and `(3)` after
uninstall/reinstall. Report `(3)` was captured at 17:49:38 CST: its new session
starts at 17:49:31 and records application services, but no launcher/browser entry
or captured startup stall. Older October 29 app-private session content returned
after reinstall, indicating restored data; reinstall alone did not establish a
clean settings/data state. The termination record is SIGKILL (signal 9), without
an attributed cause; package-update termination is recorded separately. This does
not establish a Java exception or the cause of the startup delay.

The watchdog previously cleared its `Application startup` label on the first
queued main-thread callback. That can precede Activity class loading/construction;
a transparent dispatcher's stop also left a gap before its destination entered.
Startup monitoring now continues through those gaps until a content activity has
completed resume. Browser construction is tagged before its field initializers,
and application, launcher entry/theme and browser creation phases are logged.
These changes repair missing evidence; they do not identify or fix the underlying
delay. The debug reporter also names package-update/state/freezer exit reasons.
Build evidence: `build/docs-audit/startup-handoff-monitor-build.log`, using the
app/standalone-host debug build command above. No automated tests were added or
run; startup-stack capture and the actual launch behavior need device evidence.
The owner subsequently confirms that running the app again opens it. This
confirms a repeat launch only; cold-start timing and installation/exercise of
the newer watchdog build were not reported. The initial delay remains unresolved.

## Storage permission and unavailable-location badges

The owner confirmed the pin-board error followed a missing full shared-storage
grant after reinstall. `build/infinifolder-debug-20261104-235821-407.log` records
denied local access to the ordering journal; its screenshot shows shared storage
locked. A restored preference or link is not proof of an Android permission grant.

Startup/root rendering and return from Android settings check the actual storage
grant. The pin board stays visible in Virtual root and the tree with a themed
**×** badge when unavailable. The shared access badge also uses × for other
locations awaiting their own grants. Tapping the item or badge opens the existing
appropriate access flow; the public pin board requests Android's shared-storage
permission. Pin creation/drop, unpin, label rename and pin-link deletion check
access before attempting work. Automatic refresh and page-icon resolution avoid
probing the inaccessible public board; restored board navigation returns to
Virtual root while access is missing.

After grant, an in-memory pending action resumes. Denial/cancel leaves data intact;
pin-board actions preserve the current source view while requesting access. If
Android recreates the activity while settings are open, a saved pending-board
flag opens the board after grant; captured mutations are not replayed across
recreation. Duplicate access dialogs are suppressed. Existing per-provider/SAF
grant flows remain in use.

Build command: `gradle :app:assembleDebug :viewer-host:assembleDebug --offline
--console=plain`; evidence: `build/docs-audit/pin-board-access-build.log`. No new
automated tests were added or run. Device checks remain for × in list/grid/tree,
grant/deny/cancel, return to the requested board/action, settings rotation and
revocation. The owner's manual full-storage grant itself is confirmed.

## Public pin board directory

The compact pin board is a view of **Internal storage → infini → folder → Pin board**.
Virtual root includes a **Pin board** directory entry. It uses the existing local
storage provider, `.iflink` format, shared file cards, artwork resolver and rename/
properties APIs. Normal directory browsing exposes the usual file operations;
the compact board keeps Open, Rename, Properties and Unpin readily available.
Unpin deletes the board's link, never the linked target. Non-link data placed in
this public folder can be opened/renamed normally; removing it requires the
ordinary directory view instead of the shortcut-only Unpin action.

Pin to top creates a real `.iflink` containing the target and existing embedded
artwork when available. Names are made unique without overwriting other links.
Dragging a file, folder, archive, remote item or an existing link onto empty compact
board space creates an `.iflink`. Create one link per drop; batches are rejected
without creating any links. Dropping one or multiple items onto a pinned container
instead copies into that destination through the normal assessment, confirmation,
conflict and cancellable transfer pipeline. This defaults to copy even on the same
backend. A pinned ordinary file rejects the drop rather than creating a link or
copying into its parent. The ordinary board directory uses the same distinction
between occupied container cards and empty space. Special browser pages without
a writable directory ask the user to open the location and choose a folder.

Lingering over a pinned container for 2.1 seconds opens it in the regular file area,
using its existing link navigation and display name. Hovering over an ordinary-file
pin does not open it. Dragging existing board links keeps reorder/swap behavior
and does not trigger hover navigation or copy the link into another pin's target.
An empty board shows **Drop here to pin a link** during a single-item in-app drag;
multi-item drags show a hint to copy into a pinned folder. Dropping onto the public
Pin board directory itself via Virtual root, tree or breadcrumb creates a link
using the same single-item rule. Outside the board, existing transfer rules remain.
An existing link retains its destination, display name and embedded artwork;
duplicate targets are skipped, invalid links and write failures are reported.
Empty-space link creation and pin reordering leave original targets unchanged.
Work runs off the UI thread through existing link/storage APIs, then refreshes the compact board
and the open board directory. This currently handles in-app drags, not arbitrary
external-app ClipData.

**Rename** on a board `.iflink` updates only its JSON display name, including when
invoked from the ordinary board directory listing. It preserves its filename,
position, target, embedded image and extra JSON fields, using the shared checked
replacement API. The dialog edits the display name without an extension or order
prefix. Other files retain ordinary filesystem Rename. The label supplies the
pin's tooltip/navigation title too.
Properties uses the normal link editor, including embedded icons. Changes made
in another app update the board through a debounced directory observer; returning
to the browser refreshes it too. Hidden files/cache sidecars are excluded from
the compact board. Files remain public and can be copied/backed up normally.

Existing preference pins migrate once, on a worker, without connecting to their
remote targets. The old payload remains a backup; migration is marked complete
only after every link is saved. Partial retries detect already migrated targets.
Storage failures retain the in-memory/legacy pins and record a diagnostic;
explicit Pin/Open/Unpin failures show an error. The public folder requires normal
shared-storage access. After migration, deleting the directory recreates an empty
board rather than resurrecting old preference entries.

### Pin order and filename audit

The board always displays filename order, ignoring case, independently of the
file pane's saved sort preference. Valid board `.iflink` files have numeric prefixes
such as `10 Music.iflink`, `20 Books.iflink`, `30 Pictures.iflink`. A worker audits
these names on load and after updates. Old unnumbered links get a prefix after
their existing label has been preserved in the JSON. Padding expands as needed
(`010`, `020`, …, `100`) to preserve alphabetical order; there is no fixed digit
count. Existing padding is retained when a high-numbered pin is removed.

Hold a pin and move to drag; hold and release opens its existing menu. Drop in
the middle of another pin to swap their existing order numbers. Drop between
pins to insert into an available gap (for example `15` between `10` and `20`).
Adjacent swaps also reuse their existing numbers. Only an exhausted insertion gap
requires a full reindex, restoring spacing of 10 between every pin. The audit
preserves valid gaps; malformed/duplicate numbering is repaired. Renaming a
display label does not renumber the board. Incoming batches share one destination
snapshot/number allocation and receive one final audit instead of re-enumerating
the board for each new shortcut.

The strip scrolls horizontally with a visible scrollbar and preserves its scroll
position on refresh. During a drag, **First** and **Last** spaces allow insertion
at either end. Holding near an edge scrolls to further pins. A live preview slides
existing cards into the candidate order using native view animations, shows a
faded source placeholder and marks insertion boundaries. Stable layout slots
determine the drop independently of animations. Cancel restores the original
view; only a drop changes stored order.

Container-drop/hover changes build evidence is recorded in
`build/docs-audit/pin-board-container-drop-build.log`. App and standalone-host
compilation, rather than touch interaction, is the available verification; real
single/batch folder copies, hover navigation, empty-space rejection and retained
pin reorder/swap behavior still need device verification. No tests were added or
run for this interaction change.

Ordering uses exclusive storage-provider renames, with a bounded hidden
`.pin-board-order.json` recovery plan and temporary link names. A restart resumes
an interrupted two-phase rename rather than overwriting a conflicting file. The
plan and temporary names disappear after successful completion. Failure is
reported, and the plan is retained when recovery cannot finish (for example if an
external app removed a participating link). Ordinary non-link files and invalid/
unreadable `.iflink` data are not renumbered; unreadable links cannot be reordered.
Other applications referencing a board link by its filename may need that reference
updated after an order change; the linked target itself is unchanged.
Renaming a label or ordering filenames invalidates only the affected link artwork,
parsed destination and connection-badge cache entries. This also handles swaps
whose links happen to share the same size/timestamp, while retaining other cached
icons and decoded targets.

Build evidence: `build/docs-audit/ebook-styles-pin-board-build.log` and
`build/docs-audit/pin-board-iflink-build.log`. Migration,
external edits, Rename/Properties/Unpin, restart, permissions, drag/drop and title
behavior still need device acceptance. No automated tests were run for this change.

The ordering, visual preview, menu-icon and alternate-background follow-up uses
`build/docs-audit/pin-board-order-build.log`: app and combined standalone debug
builds passed (`BUILD SUCCESSFUL in 28s`, 523 tasks). Documentation link checks
found no missing files or anchors. No automated tests were added or run;
drag insertion/swapping/cancel, First/Last drops, edge scrolling, batch pinning,
restart recovery, label-only Rename, theme/rotation and menu action checks remain
unverified on-device.

## Selection

Two-finger dragging draws a selection rectangle in ordinary or selection modes, grid/list and selectable root links. Its anchor is the midpoint when the second finger lands. It preserves initial selection, adding intersecting visible cards and removing newly covered cards when moved away. First update enters select mode. Lifting either finger finishes and consumes the remaining touch. One-finger scrolling remains available. Exit selection mode appears first in applicable long-press menus and the main menu, clearing selection. Both features are user-confirmed.

## Disk usage explorer

Properties on a directory opens the explorer. Recursive scans compute folder logical-byte totals, but the graph displays **only immediate children** of the current focus. There are no nested descendant rectangles. Directories have thick outlines; archives/packages/disk images remain leaf files at stored length. Explicitly browsed mounted directories can still be scanned.

Each visible item region shows its name and logical size on separate lines; incomplete totals are prefixed with `≥`. The path header shows available filesystem space beside the explored location when the provider reports it. This capacity value describes the filesystem, while treemap sizes describe the scanned folder contents.

Tap a folder to animate into its contents (450 ms). Large lists use navigable Other groups; synthetic groups cannot move/delete. Direct files show size. Partial immutable scan snapshots arrive roughly every 750 ms between completed listings and are labeled incomplete. Navigation works during scanning; final results preserve focus. Move/delete wait for scan completion.

Parent folder zooms to an in-memory parent or resolves/scans the provider parent above the initial scan root. A true storage root reports no parent. Header Back, Browse folder and system Back return to the file view in the focused folder. Long press actual nodes offers Browse/Move/Delete; deletion keeps the explorer open and rescans the surviving focus.

Scans are bounded to 200,000 nodes/depth 128 and do not follow symlinks. Unreadable/incomplete totals are lower bounds; logical byte sizes differ from allocated blocks and hardlinks may count more than once. Live changing directories are not atomic snapshots.

Image-viewer Back is user-confirmed working.

## Remaining acceptance

Parent beyond initial scan root, latest remote breadcrumb fix, menu/templates/pattern options, pin-board selected-set link drops and broader permission/theme/queue regressions. Current-folder explorer behavior is broadly accepted. Compilation evidence lives in the individual implementation records.

## Copy into the source directory

**Copy to…** can select the current/source directory. The confirmation appears
before a transfer is submitted and explains that existing files are kept and copies
receive unused names. Clipboard Paste uses the same confirmation/transfer path.
Store already reserves collision names such as `name (2).ext`, preserves the extension,
validates destination constraints and uses exclusive creation where supported;
no second naming implementation was added to the UI. **Move to…** still blocks the
current folder. Dropping files into their current directory also requests a
confirmed copy with unused names; dropping directly on the source icon still opens
its context menu.

The 2026-11-04 app/combined-host build passes. The owner confirms copying after
the same-directory drag correction. Confirmation Cancel, broader Copy to/Paste
variants, repeated copies, selected sets and backend-specific publication remain
separate checks. No automated tests were rerun for this acceptance record.

## Tree ordering — 2026-11-04

The sidebar and folder picker share one alphabetical sibling order, ignoring case.
It applies to Virtual root sources, application categories/public directories,
local/remote folders, archives and asynchronously loaded children. Exact name and
node key break ties deterministically; the synthetic **Create directory** action
stays last. Sorting uses display views of existing nodes, preserving node identities,
expanded branches and selection. Newly created folders use the same comparator.
Branch-line flags are computed in display order. The file pane retains its own
selected sort settings.

The app debug build passes. No automated tests were added or run; root/expanded
ordering, partial remote listings, duplicate/case-varied names, picker creation and
selection/expansion retention remain device checks.

Callers can pass `preferredViewMode` (`LIST` or `ICON`) to set the floating browser's initial view; a missing/unknown flag uses its stored preference. The toggle remains available.

List rows share one font-aware height across normal and virtualized listings in the main, floating and embedded browsers. Crossing the 48-entry virtualization threshold does not change spacing. Filename and metadata each occupy one line; long metadata is ellipsized.
