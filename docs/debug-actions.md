# Debug information

Debug builds use the pinned [libinfinibug](../libraries/libinfinibug/README.md)
for the supplied bug button, screenshot, report text, attachment choices,
directory export and ZIP sharing. Tap to prepare debug information; if no dump
directory is set, the directory picker opens directly. Long-press the button to
choose or change the destination. Add notes and exclude either attachment before
saving. No GitHub sign-in or automatic upload is used. All directory selection
and public writes go through InfiniSelect. Release builds use a no-op backend.

See the library’s [integration guide](../libraries/libinfinibug/docs/integration.md)
before adding a debug action or diagnostic contributor. Keep application-specific
state collection here; reuse the shared public API for capture and export. The
library stores its debug-only draft/cache and destination grant inside this host.
Device capture, picker grants and export still require on-device verification.

The initial application compile passed. A separate broad shared-UI suite ran
137 tests with five icon/type assertions failing (DirectoryIconResolverTest,
FreeDesktopThemeTest and MediaTypeDetectorTest); their source and tested icon/type
implementation were unchanged by this debug-action extraction. This is not a
claim that the entire shared-UI suite passes. See the library validation guide
for the debug/release package checks and outstanding device export checks.

The folder context action “Use as debug dump folder” records the destination
through InfiniBug.setDirectory using Folder’s own stable document reference.
It updates the same setting as the supplied button’s long-press chooser, without
another selection prompt. These context/settings actions are debug-only.

Writable directory results and durable access are validated by InfiniSelect inside
libinfinibug, including provider ownership and directory-create capabilities.
Do not add app-owned grant-flag checks or alternative pickers. Provider checks run
on the library worker; actual grants and exported files still need device acceptance.

2026-12-03: Folder 0.1.17/code 18 passed its normal standalone build with 210
app/hex/storage JVM tests (103/16/91). The APK includes the fixed selector decoder
and directory-result API; the test-only provider is excluded. Shared reporter
sample debug/release package checks passed. Actual directory selection and export
still require device acceptance; reselect the destination to replace an old
read-only grant.

The pinned InfiniSelect also closes hidden embedded browser sessions and reconnects
on visibility restoration, avoiding cached-client accessibility Binder traffic.
