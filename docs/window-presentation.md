# Floating and embedded browser defaults

InfiniFolder's **Settings → Floating and embedded defaults** configures the
application-wide sort order and the default appearance for floating and embedded
browser windows. The browser keeps these values in its existing app settings.
Full-screen browser surfaces use the default sort order, but do not receive the
window tint or border.

The defaults are alphabetical, ascending, a 20% theme-color background tint, and
a 1 dp pale-blue border at 50% opacity. The defaults dialog can change the
background color (blank follows the active theme), background opacity, border
color, border opacity, border width, sort field, and reverse order. Sort fields
include alphabetical name, size, last used, file type, and modified time.

**Last used** is recorded when an item is opened from Folder or InfiniLaunch.
Folder records a bounded history of up to 4,096 stable resource identities and
open timestamps. Identity keys are hashed before they are stored. Items with no
recorded use sort before used items in ascending order and after them in reverse
order. This is app usage history, not filesystem access time.

## Per-directory overrides

Floating and embedded windows read a hidden `.folder.xml` file from the opened
directory. Each property is optional; omitted values inherit the application
default. These settings do not alter files or the full-screen browser's tint and
border.

```xml
<folder version="1"
        backgroundColor="#FF18282D"
        backgroundAlpha="0.20"
        borderColor="#FFBAD8E4"
        borderAlpha="0.50"
        borderWidthDp="1"
        sortBy="name"
        sortDescending="false"
        viewMode="grid"/>
```

`backgroundColor` and `borderColor` accept Android color values; their alpha
component is controlled by the separate opacity property. Opacity values range
from `0` (transparent) through `1` (opaque); `borderWidthDp` ranges from 0
through 8 dp. A width or opacity of zero hides the border. `sortBy` accepts
`name`, `size`, `last_used`, `type`, or `modified`. `sortDescending` accepts
`true` or `false`. `viewMode` accepts `list`, `grid` (rectangular), or `staggered`.
Omitting it uses the app/session display default. These directory overrides apply
to full, floating and embedded browsers without replacing app-wide preferences.
The full-screen browser keeps its own display choice. Floating browsers keep a
separate Folder-owned choice, and each embedded browser host has a choice keyed
to its verified calling application. Changing a host's List/Grid/Staggered mode
therefore persists for that application's embedded windows without changing
Folder's full-screen layout or another application's embedded layout. An explicit
preferred mode on an individual selection request still sets that window's
initial mode. The separate **Folder configuration…** editor exposes sort and display defaults;
only its **Save** button writes the metadata. The reverse order means Z–A for names and types, largest first
for size, newest first for modified time, and most recently used first for last
use. Directories remain grouped before files.

`layout`, `visibleIcons`, `slotWidthDp`, `dockHeightDp`, and `animateMoves`
control horizontal directory strips such as the InfiniLaunch dock. Folder ignores a
malformed or unsupported `.folder.xml` and uses the app defaults.

## Directory artwork

Open **Properties → Folder configuration…**, check **Show categories instead
of folders**, then press **Save**. You can also set `directoryIcons="category"` in
a directory's `.folder.xml` to show its child
directories using raw category images from the selected icon theme:

```xml
<folder version="1" directoryIcons="category"/>
```

`directoryIcons="folder"` (also the default when omitted) uses normal folder
artwork. The setting applies to child directories in full, floating, and embedded
browsers. It does not recursively change subdirectories' own settings. Missing
category artwork falls back to normal folder icons. Explicit custom icons and
covers retain their usual priority. Refresh after editing the metadata.

InfiniLaunch's Programs root defaults to category artwork. Folder adds the setting
to existing Programs metadata only if it is absent, preserving explicit `folder`
choices and the other attributes. Old stock generated category `.icon.png` files
are removed only when their bytes exactly match the generated default; custom
artwork is preserved.

## Dialogs requested by hosted browsers

Floating and embedded browsers use the transparent `EmbeddedActionActivity` for
Properties, Change icon, Add to home, Program info and link-file/media actions.
The launcher broker also routes Change icon through this host. It hosts the
existing themed dialogs without displaying the full browser.
Remove confirmation and its result stay in the originating browser surface.
Search-result Move uses `DesktopTransferActivity` for destination, confirmation
and progress dialogs; it does not navigate the full browser to the source folder.
The cache-limit **Copy to folder…** fallback uses the same floating transfer host.
Explicit Browse actions still open a full browser when requested. Android owns
its program-information, uninstall and shortcut-confirmation screens.

When opening requires a working copy from an archive or remote source, the shared
external handoff reveals floating byte/percentage progress after 250 ms.
Nested-archive extraction uses Folder's ordinary operation progress with byte
totals, rate/ETA and cancellation, including nested synchronous cache staging.
Unknown lengths show indeterminate progress. These are read-only preparations;
copy/move destination and rollback policies are unchanged.

Validation on 2026-12-23: three real DiskCache/Stream-copy regression cases passed
in an isolated JVM harness with Android shims (known/unknown lengths and cache
hits, cancellation cleanup and nested observer restoration, background-thread
isolation). The libinfiniselect storage-boundary check passed. Gradle app
configuration is blocked by uncached Shadow 9.4.3 in Scribe; standalone core
Gradle tests are blocked by uncached test/runtime dependencies. No updated APK
or Android interaction acceptance is established by these checks.

The dependency-pin check still reports the pre-existing uncommitted Vault changes;
this work leaves those changes intact. Core and UI changes are committed and
pinned locally; those new library revisions have not been published.
