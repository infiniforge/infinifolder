# Embedded long presses and background access (0.1.20)

Folder owns the embedded file browser used by Play and other clients through
libinfiniselect. Long presses now map the ScrollView's local touch coordinates
into Folder's root view tree, including ancestor scroll offsets. They do not
combine a client screen coordinate with a hosted view origin. Menu anchors use
the complete card rectangle, including its bottom edge.

The ordinary selection browser captures the entry at touch-down. If an
asynchronous refresh replaces that card before the hold completes, the hold
is cancelled rather than retargeted to a different entry. Launcher action
loading captures the entry, anchor bounds and navigation generation before
background work; navigating away suppresses that menu. Menus include the file
name and remain within the hosted surface. File operations continue through
Folder and libinfiniselect; Play does not implement a competing file browser.

## Removal confirmations

Remove in floating and embedded browsers shows its confirmation inside the
originating browser surface, including ordinary selection views and launcher
views. Removing a directory warns that all contents will be deleted recursively
and that deletion cannot be undone. Cancel or tapping outside the confirmation
leaves the item untouched. Confirmed removal uses Folder's existing batch-delete
operation and refreshes that browser; failures are reported in place without
opening the full Folder activity.

## Background operation permission

On the first visible, ordinary Folder activity, Folder explains background file
operations and offers **Continue** or **Not now**. Continue opens Android's
battery-optimization exemption request. Already exempt applications skip the
prompt. Dismissal, denial or deferral does not block browsing or transfers and
does not trigger a repeated automatic prompt. **Settings → Background operation
access…** retries explicitly. Devices without the direct request activity fall
back to battery optimization settings, then Folder's application settings.

The manifest declares REQUEST_IGNORE_BATTERY_OPTIMIZATIONS. Notification
permission and existing foreground operation services remain independently
managed. Android and device-specific power policies can still interrupt work;
this permission does not repair hostname lookup failures or guarantee that a
remote server stays available. See Android's [Doze and App Standby documentation](https://developer.android.com/training/monitoring-device-state/doze-standby)
and Folder's [remote keep-alive policy](network-keepalive.md).

## Validation

On 2026-12-04 the normal standalone `./build.sh --max-workers=1 --console=plain
--no-daemon -Pkotlin.compiler.execution.strategy=in-process` passed: 103 app,
16 hex-viewer and 91 native storage-integration tests, with no failures or skips.
The final build completed in 4m 24s after the menu-anchor snapshot adjustment.
Core's two focused decoder tests and AAR build also passed; see
[archive decoder memory](archive-decoder-memory.md) for the broader suite's
previously recorded limitations.

`python3 scripts/verify-browser-coordinates-runtime.py` passed on Android ART
using the production helper loaded from the actual APK. It reproduces the old
empty menu rectangle and verifies full card bounds, host offsets, viewport
scrolling, correct row targeting, surface relocation and detached/foreign card
rejection. This is a view-tree regression check, not a full cross-app touch test.

The exported `app-debug.apk` is version 0.1.20/code 21. Its Android signature
verifies and its packaged manifest includes the battery-exemption permission.
APK SHA-256: `43ef4dde3c4f9e69efd8ea272a0ade4b34c31a923d2cc127ca276a150ae0add9`.

On-device acceptance should hold a file in Play's embedded Open view after
scrolling, verify the named menu and action refer to that file, then refresh or
navigate during a hold. Check the permission flow with an exempt app, a deferred
request and the explicit Settings retry. These interactive checks remain separate
from build and generated-fixture results.
