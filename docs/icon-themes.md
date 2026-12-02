# Desktop icon themes

> [Current architecture](architecture.md) and [runtime discovery](runtime-capabilities.md) describe implemented ownership. [Migration checkpoints](infinistream-migration.md) retain dated evidence; format and data-safety limits still apply.

The icon theme chooser starts with InfiniFolder's bundled default icon artwork. Additional freedesktop themes can be imported from a ZIP or TAR archive or scanned from Termux/system locations. File previews and explicit custom icons take precedence where applicable.

## InfiniFolder Default

The supplied artwork in `libraries/libinfiniui/themes/icon-theme/default theme` is bundled in InfiniFolder as
**InfiniFolder Default**. This source is the pinned
[canonical icon-theme repository](https://github.com/infiniforge/infini-icon-theme),
included by libinfiniui as a Git submodule. The UI library build packages its
tracked artwork and metadata directly; InfiniFolder does not keep a separate
copy. The additional place/category artwork and aliases live in the canonical
repository's `icon/place-category-artwork/` directory and are composed into the APK theme during this
same packaging step. Directory aliases use marks at 60% total size (including the white outline),
with 85% artwork alpha and independent 50% outline alpha. Category icons use
the matching source at full size and full artwork alpha, with a 50%-alpha white
outline and no backing or label. The build writes scaled overlay intermediates to
`libraries/libinfiniui/ui-android/build/generated/default-icon-theme/generated-overlays/`.
Matching emulator ROM suffixes use a 75%-size, white-outlined architecture stamp over their
binary or disk base. The `corporate/` variants are
used for directory aliases and `corporate alternates/` for category/release
aliases. Missing CSV artwork is logged while existing theme fallbacks remain.
Other freedesktop themes are not preloaded into the APK.
Its source is a Freeicon SVG/CSV
bundle; the app-ready archive follows the
[freedesktop.org icon theme layout](https://specifications.freedesktop.org/icon-theme/latest/),
with `index.theme`, a scalable directory and logical icon names. The package includes logical names for extensions, MIME types, directory variants,
URI schemes and generic fallbacks. Original directory aliases and new folder/place
aliases are composed directly from the current CSV artwork and base SVGs; stale
pre-generated directory drawings are not used for these compositions.

With no stored theme preference, the app selects this default. Existing named selections and
MIME/URI/per-file overrides are retained. Existing installations using the old
absence-of-preference fallback now receive the new default; the old format did not
distinguish that from never selecting a theme. Selecting **Built-in icons** explicitly
now stores an empty preference and keeps the legacy generated artwork on restart.
The browser labels the new choice **Bundled default**. Imported copies have their
own normal theme ID and can be selected separately.

The bundled choice uses the app preference ID `builtin:infinifolder-default`;
its exported freedesktop directory ID is `infinifolder-default`. This separates
the immutable bundle from imported copies without changing standard theme IDs.
The existing extraction and SVG renderer are reused. One dedicated worker stages
the asset archive into versioned app-private storage, then publishes it by rename.
Icon requests can cancel their wait without cancelling shared setup. No extraction
runs on the UI thread, and setup failure logs an error and allows normal fallback.
The existing memory and disk render caches include the bundle revision. The
generated revision is a runtime getter rather than an inlined Kotlin constant, so
artwork-only incremental builds cannot retain an older extraction/cache key. Artwork
remains available locally across restarts; no remote theme retrieval is needed.
Cancelled requests and requests finishing after a theme/registry change do not
publish their fallback/old artwork into the current listing cache.

Explicit rows in `file-icon-overrides.csv` are visual assignments: the longest
matching filename extension selects its icon directly, even when the existing MIME
identity is broad. MIME rows apply to their already-resolved MIME. When a matching
MIME assignment has a stamp and the extension assignment has only a plain base,
the stamped MIME icon wins. These assignments also feed the local fallback renderer,
so a plain generated base is not shown while theme artwork loads. Other metadata-
derived extension aliases keep their existing resolved-MIME checks. This selects
artwork only; it does not add or change type detection, MIME identity, or thumbnail
behavior.
Scheme-specific logical names are tried before the existing shared scheme
fallbacks, so FTP, SFTP, SMB, magnet and other supplied schemes can retain their
own artwork.

Regenerate only the app-ready package from the project root:

```sh
python3 libraries/libinfiniui/themes/icon-theme/icon/scripts/build_icon_theme.py
./gradlew :app:assembleDebug --console=plain
```

The theme source is used directly by the build. `:libinfiniui:ui-android:prepareDefaultIconTheme`
generates Kotlin metadata and the app-ready ZIP under `libraries/libinfiniui/ui-android/build/generated/`;
the shared UI artifact packages that ZIP once in each consuming APK. Applications
use the declared shared theme source instead of maintaining their own copies. Gradle
tracks the source art and packager inputs. Python 3.9+ is required (override the
executable with `-PiconThemePython=/path/to/python3`).

The explicit packaging command above also creates `index.theme` and generated
`scalable/` aliases inside the source theme, plus the portable import archive
`libraries/libinfiniui/themes/exports/infinifolder-default.zip`. ZIP entries contain real SVG bytes,
including on platforms without symlink support. Import that ZIP through Settings.
Member order, timestamps and the compiled content revision are deterministic.
The old `scripts/build-default-icon-theme.py` command forwards to this packager.
`generate_icons.py` explicitly regenerates source art from the reviewed base
assignments directly into the canonical source directory. `build_freeicon_pack.py`
exports the current source for contributor review without copying old exports
back over edited artwork.

Rendered directory theme icons are cached per target and target revision, even
when their authority source has the same directory MIME type. A plain folder
cannot replace Home, Music, Downloads, or another folder's stamped artwork in
the shared bitmap cache. Explicit covers from the same artwork source can still
share their rendered pixels.

Unspecified folders use `base-fallback-folder.svg`, without the FOLDER badge or
nested folder marker. Known special directories retain their variants. Mounted
archive roots use their backing file's MIME/extension theme icon, including ZIP,
7Z and package-specific artwork; internal archive directories remain folders.
Saved MIME customizations retain priority. Generic archive fallbacks use the
archive base instead of the directory-with-archive subtype. Directory covers
retain their normal precedence.

The debug app build passes (`build/theme-source-integration/app-build.log`). No
tests were added or run. Handset folder/archive display, theme switching and
restart persistence on this revision remain unverified.

Additional icon themes remain importable at runtime. Their source licenses and
provenance are kept in the repository, but optional theme archives are no longer
packaged in InfiniFolder.

Folder diagnostics in debug captures include the selected and active theme IDs,
bundle revision, folder candidate names and selected alias, canonical artwork
path, file size, memory/disk/decode result, and SVG rendering errors. The UI state
snapshot retains the latest 128 lookup decisions plus up to 64 displayed directory
cache records. Snapshot collection uses memory only and does not trigger artwork
discovery or clear icon caches.

ZIP extraction reads Unix symlink modes from the ZIP central directory. Compact
bundled aliases must resolve to the source SVG, rather than writing the alias
path text as an SVG file. The bundled install format is versioned separately
from artwork content so upgrading automatically re-extracts older broken installs.

Listing refreshes rebuild card artwork callbacks even when entries are unchanged:
each load advances the request generation, so retaining old callbacks would leave
the initial fallback visible. Scroll position and authoritative bitmap caches are
preserved while the new callbacks bind to the current generation.

The theme compositor tightly fits bases to square surfaces without added
borders. Folder fronts and binary monitor bodies use explicit center anchors:
transparent space below the folder balances its tab, and space above the monitor
balances its stand. Other base spacing comes only from aspect-ratio letterboxing.
Folder overlays use 60% of the canvas including the outline, leaving about 3 px
inside the front at 128 px; file overlays remain at 75%. Base, overlay and category
outputs are grouped under generated-bases, generated-overlays and
generated-categories. The shared floppy base depicts a 3½-inch disk with a small
infinity mark on its label. Source crop maintenance and the exact composition
rules are documented in the theme repository's `icon/PIPELINE.md`; normal Android
builds still need only Python for theme packaging. Bottom labels share geometry
with the generated runtime fallback metadata.

Folder/place and category artwork now share one CSV catalog and generation path.
The old folder-overlay SVGs live directly in `place-category-artwork/`; colliding
names have explicit outline variants. The first available CSV source wins an
alias, including fallback rows for unfinished proposals. Every source retains an
explicit artwork alias. Corporate place/category variants remain the sole source
exception. New artwork is reviewed twelve icons at a time under `drafts/`, which
the packager never searches. Accessibility, System and Other are described
proposals in the catalog; existing Android category aliases are reused.

## Directory shortcuts in embedded browsers

A `.iflink` pointing to a directory uses the destination's directory name and
metadata for both first rendering and cached theme redraws. Its containing
folder's `directoryIcons` setting selects category or folder artwork, independent
of the style used when browsing the target in another listing. Explicit shortcut
icons and destination artwork overrides retain their existing priority. Restoring
a directory icon must not feed the `.iflink` file metadata into the file/container
renderer: that previously replaced dock folder shortcuts with generic archive boxes.
Debug snapshots include directory-shortcut cache records and their target/style.
