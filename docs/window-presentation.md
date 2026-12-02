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
The separate **Folder configuration…** editor exposes sort and display defaults;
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
