# Storage boundary validation

The client boundary separates a resource's authoritative URI from its current
Android content URI. Infinifolder owns backend routing and credentials;
libinfiniselect returns both values, resolves authoritative locations lazily,
and handles relative locations without requiring client-side backend parsing.
The library has no InfiniSuite implementation dependency.

The current libinfiniselect application clients are Infinifolder, Infinimedia
and InfiniScribe. Infinimedia and Scribe can use local files and SAF without
Infinifolder; installing Folder adds its optional provider and backend routing.
Infinikey is not a client: its separate document provider serves its own
keyboard layout/theme data, and it does not use libinfiniselect. Planned app
directories are not included in current validation claims.

## Automated coverage

The application unit tests exercise proxy read completion, EOF, stalled sources
and invalid ranges. Existing provider tests cover guarded saves, revisions,
capability validation, stream closure and backend/container operations. Standalone
builds validate that consuming apps cannot link Infinifolder implementation types.

libinfiniselect also supplies StorageAccessDeviceTest. It exercises its own real
ContentResolver provider, reopening and seeking an owned descriptor, Android tree
intent flags, and rejection of persistence for temporary references. Assemble with:

```sh
./gradlew :select-android:assembleDebugAndroidTest
```

Run on an attached Android device with:

```sh
./gradlew :select-android:connectedDebugAndroidTest
```

An instrumentation APK building successfully does not mean its tests ran.

## Relay permission regression

Version 0.1.2 protects the relay's token paths with a signature permission while
leaving the authority-root resolver public. Ordinary clients receive URI grants;
they do not request the signature permission. Previously, exported and
unprotected token paths caused Android to skip ordinary grant bookkeeping, and
the provider's explicit `checkUriPermission` then rejected reads. See
[Android's grant handling](https://android.googlesource.com/platform/frameworks/base/+/66f21e8a188554adb035812694f3f8294b5fb1b3/services/core/java/com/android/server/uri/UriGrantsManagerService.java#1138).
The resolver now grants as the provider owner to the framework-verified caller
and verifies the grant before returning a content link. Read checks remain in
place; backend access still runs under the provider identity after authorization.

Run from this repository on Android/Termux with an SDK and JDK installed:

```sh
./build.sh --console=plain
python3 scripts/verify-selection-permissions-runtime.py
```

The regression loads the actual APK's binary manifest using Android's
`AssetManager` and checks token-path permissions using Android's `PathPermission`
matcher. It checks exported resolver access configuration, grant delegation,
protected read/write paths and signature permission protection. The old 0.1.1
APK failed the protected-path assertion; the new 0.1.2 APK passed all eight
checks. The APK SHA-256 values from these runs are:

| APK | SHA-256 |
| --- | --- |
| 0.1.1, failing | `79d4aa5b3d16d9f5100ef77e4d27ab6d8e98a13ea56b5bc03c7fa6c80d14c129` |
| 0.1.2, passing | `76ceb21aa3d2a4ab2dbd42fd86770f6535900a3136ef50a08d47774ee8a07cfc` |

The 0.1.2 APK build passed. All three unit-test tasks were explicitly rerun:
53 app, 91 storage-engine and 16 hex-viewer tests passed with no failures,
errors or skips (160 total). The packaged manifest reports version code 3.
This regression runs real Android XML/path APIs,
but does not register the provider, create a cross-UID grant, open a remote
resource or play/render its contents. No ADB device was attached for those
end-to-end checks. Install the new Infinifolder APK and reselect/re-resolve a
resource in the 0.1.1 Scribe/Media clients to request a fresh grant.

## Required device acceptance

Repeat on supported Android versions with Infinifolder and each current client
installed, then with Infinifolder absent/disabled for Infinimedia and InfiniScribe.
Use a third-party SAF client as well as InfiniScribe and Infinimedia. Infinifolder
is both a provider and a libinfiniselect client, so its internal operations are
not a substitute for cross-UID client checks. The execution status of these
checks belongs in the audit report; this checklist is not evidence of execution.

| Scenario | Expected behavior |
| --- | --- |
| Single/multiple read selection | Content and authoritative URIs are returned separately; every selected item remains independently openable |
| Playlist persistence | Authoritative URIs are serialized; relay content URIs never become playlist locations |
| Relative playlist entries | Resolve against the playlist's authoritative location, including remote and nested archive paths |
| Reopen after relay expiry | Request a fresh content URI from the saved authoritative URI |
| Directory selection | Standard tree URI and only the granted read/write/prefix/persist flags |
| Editable selection/create | Write through granted descriptor/stream, reopen to verify exact bytes |
| Infinifolder absent or floating overlay unavailable | SAF remains usable without loading storage engines into the client |
| Local and seekable remote/image entry | Native proxy descriptor supports nonsequential reads without complete materialization |
| Sequential/compressed entry | Reliable pipe remains a stream; seek probe reports unsupported |
| Native write unsupported | No silent downgrade to a read-only or staged random-access handle |
| Open/seek/read/write failure | Provider error is observable, including failures after stream open |
| Consumer closes early | Worker closes its backend stream; proxy release closes its device and callback thread |
| Concurrent open/close | Bounded handles; a failed open releases its allocation |
| Process recreation | SAF document IDs persist; credentials remain in Infinifolder; backend may require reconnection |
| Revocation/expired relay | Current content access fails; resolve a fresh link from the retained authoritative URI |
| Malicious requesting-package extra | URI grants use the framework caller identity |
| Save request with unauthorized source | Caller cannot use Infinifolder as a read-permission deputy |
| Tree traversal across roots | isChildDocument rejects an unrelated document ID |
| Loading directory | Cursor notification causes SAF to requery pending listings |
| Archive/image create and modification | Backend capabilities and existing guarded publication/recovery remain authoritative |

Directory references used for grouping/navigation hints confer no sibling-file
permission. To browse them, request an explicit directory/tree grant. Floating
read relay references and persistent SAF references have different lifetimes.
Neither the library nor proxy bridge copies a whole file to emulate seeking.
Document renderers and codecs may explicitly stage data when their APIs need it;
those policies belong to the consuming application/library.

Proxy descriptor callback semantics follow Android's
[ProxyFileDescriptorCallback contract](https://developer.android.com/reference/android/os/ProxyFileDescriptorCallback).

## Executed local Android descriptor probes

The audit ran `scripts/verify-storage-runtime.py` through Android app_process64
without installing an APK. Six checks cover native seek, positional reads,
nonseekable reliable pipes, producer error delivery, consumer-close delivery,
and repeated descriptor closure without a leak. The audit records the exact APK
hash. The script accepts `--select-jar` for the compile artifact from an isolated
checkout; its runtime classes still come from the supplied APK.

These probes do not exercise Folder's actual proxy callback, backend connection,
picker UI, cross-UID permission grants or a third-party caller. Unit tests cover
proxy read completion and access-mode classification, including write-only
descriptor flags with the read-access bit disabled. Full device acceptance remains the table above.

## Authoritative URI revision verification (2026-11-13)

- Infinifolder: `:app:testDebugUnitTest :app:assembleDebug` passed (53 tests,
  no failures) and produced `app/build/outputs/apk/debug/app-debug.apk`.
- libinfiniselect: `:select-android:assembleDebug` and
  `:select-android:assembleDebugAndroidTest` passed. Its local JVM unit-test
  task has no source tests. The Android instrumentation APK compiled, but was
  not run because `adb devices` reported no attached device.
- Infinimedia: `:viewer-audio:testDebugUnitTest assembleDebug` passed (90
  tests, no failures). Its documented `./build.sh` also passed with the updated
  pinned dependency and copied `InfiniMedia-debug.apk` to the repository root.
- Runtime checks across UIDs, Android URI grants, Folder-present/absent
  fallback, and live SFTP/archive/filesystem-image access remain unverified on
  a device. Compilation and JVM playlist tests do not establish those behaviors.

## Selected archives and SFTP read recovery (0.1.15)

The standalone app wrapper passed with 103 application tests, 16 hex-viewer
tests, 91 storage-engine tests and 131 Store tests. The two opt-in SFTP integration
cases skip in the ordinary app build. Separately, the Store checkout's complete
131-test suite passed with the generated local SSH fixture enabled; only the
unrelated legacy real-server test skipped. Forced TCP drops and blackholed
connections verified exact stream/range resumption, bounded inactivity recovery,
new SSH sessions and rejection of changed files. Fixtures contain generated keys
and synthetic bytes; no personal server, media or credentials are used.

The signed 0.1.15/code 16 APK includes the new read-resume backend. Android ART's
packaged relay-permission check passed for the actual manifest and protected token
paths; it does not execute a cross-UID read. The speculative browser lifetime
service was removed after the user identified SFTP disconnection as the problem.
No third-party source edits are part of these changes.

The selector's existing directory relay accepts selected archive files and keeps
opaque file identities separate from browsable container identities. Play 0.5.6
passed its generated archive/CD Android ART probes through that contract. Real
cross-app archive navigation, the user's SFTP server and device UI acceptance
still need confirmation after installing both updates.


## Remote keep-alives (0.1.18)

On 2026-12-04 the complete documented `./build.sh --max-workers=1 --console=plain
--no-daemon -Pkotlin.compiler.execution.strategy=in-process` passed with 103 app,
16 hex-viewer and 91 storage-engine tests. The APK declares 0.1.18/code 19 and
pins Store `1cc8dc4`. Separately, Store's standalone test/assemble run passed
137 tests with zero failures and one unrelated opt-in case skipped. Its real
loopback SSH idle/reconnect test and generated FTP control-server tests ran.

The tests establish periodic idle SSH traffic, FTP NOOPs with command-lock
serialization, dedicated transfer isolation, scheduler replacement/cancellation,
byte-exact SFTP reconnect/resume and unchanged sources. Native backend APIs are
used without editing third-party libraries. Real SMB/WebDAV/FTPS server policy,
Android suspension and cross-app remote reads remain device/server acceptance;
see [connection policy and limits](network-keepalive.md).
