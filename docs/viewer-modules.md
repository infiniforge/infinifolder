# Companion applications and Android handoff

Infinifolder is the file manager and optional storage provider. It keeps its own
image inspector and hex/raw-media inspector. Document, audio, and video
experiences belong to independent companion apps, which receive Android intents,
content URIs, and grants rather than Folder source or private files.

| Application | Current ownership | Storage relationship |
| --- | --- | --- |
| [Infinimedia](https://github.com/infiniforge/infinimedia) | Audio/video player, queues, playlists, visualizations, casting, and player themes | Uses `libinfiniselect`; local/SAF access works without Folder |
| [Infiniscribe](https://github.com/infiniforge/infiniscribe) | Text/document/ebook/font viewers and supported editing | Uses `libinfiniselect`; local/SAF access works without Folder |
| [Infinikey](https://github.com/infiniforge/infinikey-ime) | Android keyboard, layouts, input settings and owned-document provider | Uses `libinfiniselect` for file actions; its DocumentsProvider publishes only IME-owned data |
| [InfiniCanvas](https://github.com/infiniforge/infinicanvas) | Raster/layer/palette/animation editing | Uses `libinfiniselect`; reusable codecs stay in Canvas |
| [InfiniWave](https://github.com/infiniforge/infiniwave) | Multitrack audio editing and synthesis profiles | Uses `libinfiniselect`; Sound/Synth own processing |
| [InfiniMesh](https://github.com/infiniforge/infinimesh) | Read-only STL and G-code viewing | Uses `libinfiniselect`; mesh parsing/rendering stay in Mesh library |
| [InfiniLaunch](https://github.com/infiniforge/infinilaunch) | Android Home, Programs, dock and workspaces | Uses Folder public capabilities through `libinfiniselect`, with explicit unavailable states |
| [InfiniPlay](https://github.com/infiniforge/infiniplay) | Bundled in-process emulation, controllers, imports and saves | Uses `libinfiniselect` for browsing and archive entry access; emulator working files stay private |

InfiniTrack, InfiniSkin and InfiniStep remain documentation-only plans. The
implemented companion apps above are independent runtime integrations, never
Folder Gradle dependencies. A local/SAF fallback belongs exclusively to
libinfiniselect when Folder is absent; an installed-Folder error is not a reason
for an application to launch its own picker.

## URI and grant boundary

Current clients use `libinfiniselect` for file selection and resource resolution.
It keeps the authoritative resource identity distinct from a temporary Android
access URI. When Folder is installed, its `com.infinifolder.selection` provider
resolves its supported remote/container locations. The receiving app retains
Android URI grants and can continue using local and SAF sources without Folder.
For **Queue all media in InfiniMedia**, Folder sends a directory document URI and
its authoritative identity. Media uses `FolderStorage.list` to recursively enumerate
that directory and resolves each playable item through `InfiniSelect`.

The client does not bundle Folder's Store/Vault implementations. Seekable handles
remain positional when the provider supports them; sequential inputs remain
streams. A reader may stage input for its own parser, but that is application
policy. See [libinfiniselect](libinfiniselect.md) and
[storage validation](storage-validation.md).

## VMU files in InfiniPlay

When InfiniPlay is installed and its exported PlayActivity is enabled, Folder
associates `.vms` files (case-insensitive) with Play. Existing saved Open with
choices take precedence. Without Play, normal file-opening behavior remains.
The handoff uses ACTION_VIEW with a read-granted relay content URI, the original
filename/MIME and authoritative resource URI, including remote and archive-backed
files. Play owns VMU import, validation and emulation.
