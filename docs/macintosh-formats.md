# Macintosh formats

InfiniFolder browses the following Macintosh containers using Vault's existing
directory navigation and file access APIs. All new format handlers are read-only.

| Format | Scope |
| --- | --- |
| DMG (UDIF) | Positional virtual disk with raw, zero, ADC, zlib, bzip2, LZFSE and LZMA runs. HFS-family, APFS and other supported partition filesystems work through the existing image browser. Encrypted and multi-segment images are outside this implementation. |
| Sparse image (`.sparseimage`) | Read-only single-file sparse disk image. |
| Disk Copy 4.2 (`.dc42`, `.image`, `.img`) | 84-byte header and raw data region, excluding tag bytes. |
| Raw HFS/HFS+/HFSX, HFV, Toast, APFS | Existing HFS-family and ISO readers, plus new APFS volume and directory navigation. |
| StuffIt (`.sit`), StuffIt 5, StuffIt X (`.sitx`), classic self-extracting archives (`.sea`) | Catalog and fork extraction using the bundled New The Unarchiver decoders. Codec/variant and password limitations apply. |
| BinHex (`.hqx`), MacBinary (`.bin`, `.macbin`), AppleSingle/AppleDouble | Decode data and resource forks. Generic .bin and .as names require content identification. |
| Compact Pro (`.cpt`), PackIt (`.pit`) | Read-only catalogs and forks. |
| XAR (`.xar`, signature-detected macOS packages) | Existing pinned 7-Zip binding. |

Resource forks and Finder info in classic archives and supported HFS files are
represented by AppleDouble `._name` sidecars alongside their data forks. Enable
hidden-file display to see these sidecars individually. Copy both files (or the
containing directory) when transferring a Macintosh file that needs its forks.
The existing HFS reader's restrictions on compressed files, unsupported aliases,
hardlinks, extended attributes and dirty volumes remain in place.

APFS exposes each volume under a named directory. Unencrypted regular files are
read from extents; compressed APFS file extraction is limited to 64 MiB. APFS
symlinks, special files, file resource-fork metadata and encrypted volumes are
not supported. Classic archive inputs and individual decoded forks are limited
to 64 MiB; StuffIt X solid streams to 32 MiB. The reader reports failures for
unavailable codecs and oversized input.

Disk Copy 6 NDIF, sparsebundle directories, classic MFS and additional Macintosh
self-extractor variants remain uncovered. Physical disk and filesystem images
are subject to the same provider and filesystem compatibility constraints as
other Vault formats. Real-world format coverage is not exhaustive.
