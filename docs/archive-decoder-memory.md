# 7z browsing and decoder memory (0.1.20)

Folder pins Vault's header-only 7z enumeration and Core's decoder-overhead
allowance. Folder remains the archive/storage owner; client applications browse
and read entries through libinfiniselect. Play does not gain an archive reader.

The previous 65536 KiB total decoder limit rejected a valid 64 MiB LZMA2
dictionary needing 65570 KiB. Version 0.1.19 added a 1 MiB working reserve
to its 16–64 MiB dictionary allowance. A subsequent report required 98338 KiB (a 96 MiB dictionary plus
bookkeeping), exceeding that version's 66560 KiB limit. This was a decoder
policy rejection, rather than a reported Java OutOfMemoryError.

Version 0.1.20 uses one quarter of the maximum Java heap, clamped to 16–128 MiB,
plus the 1 MiB reserve. Total limits are 17–129 MiB. A 512 MiB heap therefore
accepts 64, 96 and 128 MiB dictionaries; smaller heaps have smaller budgets.
Larger requirements still fail. This is a per-decoder bound, independent of
disk cache capacity; it does not guarantee that concurrent decoders or other
application allocations cannot exhaust the process heap.

Vault lists header entries without initializing/skipping each file decoder.
Encoded archive headers may still need their own bounded decoder. Listing does
not establish that payloads are intact; actual entry reads retain codec and CRC
validation. Solid archives may still need to decode earlier entries to open a
later member. This does not add extraction or bypass remote/provider access.

Generated checks cover 64, 96 and 128 MiB dictionaries, rejection of a 256 MiB
dictionary, successful metadata listing with a deliberately damaged payload,
and failure when that damaged payload is opened. No user game archives are
included as fixtures. Device acceptance and remote solid-archive throughput
remain separate from these checks.

A small file late in a solid LZMA block can use the packaged native decoder.
This uses the same positional storage handle, checks the dictionary limit and
verifies the returned file. A 7z block with a large preceding file still has to
decode that prefix. Neither the archive nor the preceding file is staged.

## Validation

The expanded Core decoder tests and AAR build passed on 2026-12-04. Fixtures
reproduce both the original bookkeeping rejection and the newer 96 MiB limit
rejection, then decode successfully with the expanded budget. Fixtures are
generated and contain no game data. Folder's 0.1.20 build validation is recorded
in [embedded browser and background access](embedded-browser-background.md).

### Previous 0.1.19 build

The normal `./build.sh --max-workers=1 --console=plain --no-daemon
-Pkotlin.compiler.execution.strategy=in-process` completed on 2026-12-04.
Results: 103 app, 16 hex-viewer and 91 native storage-integration tests passed.
The produced APK is 0.1.19/code 20. Both new decoder tests and Core's AAR build
passed; Vault's 51 Android unit tests and AAR build passed with Folder's declared
library closure. The wider Core test run still reported 16 transfer-fixture
failures out of 148 tests, including unsupported parent lookups; no transfer
implementation was changed for this fix.

Vault's older standalone bootstrap rejects a historical dependency URL alias.
That separate bootstrap limitation was not bypassed or changed: the Vault check
used the documented composite dependency-directory setting with Folder's pinned
library sources. This is not a claim that the older standalone bootstrap passed.
Actual remote archives and on-device browsing still need acceptance.

Large LZMA members also use the bounded native stream when the dictionary fits
the configured allowance. Output passes through a 128 KiB pipe and the existing
positional block cache. Closing a partial read cancels the producer. Full reads
retain CRC and declared-size verification.
