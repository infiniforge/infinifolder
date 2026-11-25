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
        sortDescending="false"/>
```

`backgroundColor` and `borderColor` accept Android color values; their alpha
component is controlled by the separate opacity property. Opacity values range
from `0` (transparent) through `1` (opaque); `borderWidthDp` ranges from 0
through 8 dp. A width or opacity of zero hides the border. `sortBy` accepts
`name`, `size`, `last_used`, `type`, or `modified`. `sortDescending` accepts
`true` or `false`. The reverse order means Z–A for names and types, largest first
for size, newest first for modified time, and most recently used first for last
use. Directories remain grouped before files.

`layout`, `visibleIcons`, `dockHeightDp`, and `animateMoves` continue to control
horizontal directory strips such as the InfiniLaunch dock. Folder ignores a
malformed or unsupported `.folder.xml` and uses the app defaults.
