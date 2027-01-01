# Infinifolder documentation

These pages document Infinifolder's file manager, storage backend/provider,
format handling, and integration boundaries.

## Start here

- [Application description and implementation status](APPLICATION.md).

- [Infinifolder architecture and storage ownership](architecture.md)
- [Standalone build and test guide](android-builds.md)
- [Companion applications, VMU file defaults and Android handoff](viewer-modules.md)
- [libinfiniselect storage boundary](libinfiniselect.md)
- [InfiniLaunch Programs provider](launch-programs.md)
- [Storage validation and device acceptance](storage-validation.md)
- [Embedded long presses and background access](embedded-browser-background.md)
- [Archive decoder memory budget](archive-decoder-memory.md)
- [Remote keep-alive policy and protocol limits](network-keepalive.md)
- [Directory Properties, category artwork and scan validation](directory-properties.md)
- [Navigation, browser view modes, menus, selection and disk usage](navigation-menus-disk-usage.md)
- [Recursive file search](search.md)
- [Breadcrumb disk space profile](breadcrumb-space-profile.md)
- [Floating and embedded dialogs, transfer progress, appearance and sort defaults](window-presentation.md)
- [Floating browser controls and backdrop](floating-launcher-shortcuts.md)
- [Runtime capability discovery](runtime-capabilities.md)
- [Implemented file formats](file-formats.md)
- [Visual media fixture corpus and Android render harness](../filesystem-test-images/images/README.md)

## Companion app documentation

Each application owns its detailed behavior and build instructions:

- [Infinimedia documentation](https://github.com/infiniforge/infinimedia/tree/main/docs)
- [Infiniscribe documentation](https://github.com/infiniforge/infiniscribe/tree/main/docs)
- [Infinikey documentation](https://github.com/infiniforge/infinikey-ime/tree/main/docs), including its InfiniSelect file actions and app-owned document provider.

Infinifolder's `docs/history/` and dated validation reports preserve historical
implementation records. They do not replace current app-owned documentation or
standalone build instructions.

## Shared ecosystem documentation

- [InfiniForge ecosystem map](ECOSYSTEM.md) — generated overview; synchronized from the organization manifest.

- [File selection and storage gateway](storage-gateway.md).

Selected-container listing and shared SFTP recovery are documented in [the selector boundary](libinfiniselect.md#container-relay-0115).

- [Shared debug actions](debug-actions.md): supplied button, long-press destination and report export.

## Additional guides and records

Dated validation and migration reports retain the scope of their recorded revision.

- [Infinifolder Android file and URI registration](android-file-uri-registration.md).
- [InfiniSuite architecture audit and separation](architecture-audit.md).
- [Audio file identity and Infinimedia defaults — 2026-11-11](audio-identity-defaults.md).
- [Back navigation](back-navigation.md).
- [CAB support](cab-support.md).
- [Code consistency audit and future task list](code-consistency-audit.md).
- [Common locations and destination suggestions](common-locations.md).
- [TAR and compressed image mutation](compressed-container-writes.md).
- [Concurrent operations and activity overview](concurrent-activity.md).
- [Container mutation batches](container-batching.md).
- [Container integrity and publication validation](container-integrity-validation.md).
- [Container links and Virtual root](container-links.md).
- [Copying into mounted images and ZIP containers](container-targets.md).
- [Device dump follow-up](device-dump-follow-up.md).
- [Shared disk cache policy](disk-cache-policy.md).
- [Ext2, ext3 and ext4 image writes](ext-image-writes.md).
- [External editing and source conflict checks](external-edit-writeback.md).
- [FAT deleted-file recovery](fat-deleted-file-recovery.md).
- [Remaining work](feature-todo.md).
- [File handler stub and false-success audit](file-handler-stub-audit.md).
- [Hex viewer and editor](hex-editor.md).
- [HFS image support](hfs-support.md).
- [Text and file-icon artwork follow-up](icon-artwork-follow-up.md).
- [Icon system repair](icon-system-repair.md).
- [Desktop icon themes](icon-themes.md).
- [IFF palette cycling](iff-color-cycling.md).
- [Image animation](image-animation.md).
- [Directory-based image browsing](image-directory-browsing.md).
- [Image formats](image-formats.md).
- [Image inspector and Canvas](image-inspector.md).
- [Image processing through Canvas](image-processing.md).
- [InfiniFolder — Android Content Integration and Universal Format Translation](infinifolder_android_content_integration.md).
- [InfiniStream migration checkpoints](infinistream-migration.md).
- [Infinifolder Library Extraction and Stream Architecture](infinistream_architecture_codex.md).
- [Library migration completion — checkpoint 31](library-migration-completion.md).
- [Magnet networking diagnosis and changes](magnet-networking.md).
- [Transfer metadata and filesystem integrity](metadata-integrity.md).
- [Connection badges on remote icons](network-icon-badges.md).
- [Application notification badges and launcher opt-in](launch-programs.md#application-notification-badges).
- [NTFS image support](ntfs-support.md).
- [Operations, progress and diagnostics](operation-feedback.md).
- [Unfinished downloads link directory](partial-download-discovery.md).
- [Partial FAT recovery and byte-range reports](partial-fat-recovery.md).
- [Complete disk image fixtures](partitioned-disk-fixtures.md).
- [Project status](project-status.md).
- [RAR, ARJ, integrity and unreadable-source handling](rar-arj-and-integrity.md).
- [Recent external links](recent-external-links.md).
- [Remote archive transfer caching](remote-archive-transfer-performance.md).
- [Resource artwork and sibling PNG caches](resource-icons.md).
- [RIPscrip graphics](ripscrip-graphics.md).
- [Roadmap](roadmap.md).
- [SFTP channel opening and reconnect indication](sftp-channel-recovery.md).
- [SFTP native transfer strategies](sftp-server-side-transfers.md).
- [Static SVG and audio associations — 2026-11-11](static-svg-audio-defaults.md).
- [Storage API consistency](storage-api-consistency.md).
- [Recorded storage failure investigation](storage-failure-investigation.md).
- [Filesystem limits and destination preflight](storage-filesystem-limits.md).
- [Supported type inventory](supported-types-inventory.md).
- [SVG color cycling performance correction (historical)](svg-cycle-performance.md).
- [SVG-to-IFF authoring tool](svg-to-iff.md).
- [Termux command links](termux-command-links.md).
- [Authoring thumbnails and image navigation — 2026-11-11](thumbnail-order.md).
- [Torrent checkpoint safety checks](torrent-checkpoint-safety.md).
- [Cancelling ordinary copies and moves](transfer-cancellation.md).
- [UFS and legacy archive support](ufs-and-legacy-compression.md).
- [WebDAV provider](webdav-support.md).

- [7z metadata browsing and bounded decoder overhead](archive-decoder-memory.md).

- [Direct USB mass storage and native removable volumes](usb-storage.md).

- [Macintosh archives and disk images](macintosh-formats.md).
