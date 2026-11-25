# GitHub repository guidance

## Automated build

The [Standalone build workflow](workflows/standalone.yml) checks that Infinifolder can build from this repository and its pinned dependencies. It runs on pushes to `main` that change build or source files, on every pull request, and when started manually. Pushes that change only `docs/**`, `README.md`, or `LICENSE.md` are excluded from the push trigger.

The workflow uses Ubuntu 24.04, JDK 21, Python 3.12, Android platform 36, build tools 35.0.0, NDK 27.2.12479018, and CMake 3.22.1. It runs the build-environment and repository-inventory checks, fetches and verifies only pinned source dependencies, then runs:

```sh
./build.sh --max-workers=2 --console=plain
```

That command assembles the Android debug APK and runs the app and hex-viewer JVM unit tests. The storage-engine filesystem/JNI integration cases run on Termux; the workflow does not report them as Linux-host tests. The standalone prerequisites and local command are in the [Android build guide](../docs/android-builds.md).

## Application behavior documentation

- [Recursive search](../docs/search.md) covers search matching, archive/filesystem-image traversal, keyboard-aware dialogs, and embedded launcher drags.
- [InfiniLaunch Programs integration](../docs/launch-programs.md) covers the provider and desktop transfer contract.
- [Floating browser behavior](../docs/floating-launcher-shortcuts.md) covers outside-tap and app-switch dismissal, search, and drag/drop lifecycle.

The workflow pins GitHub Actions by commit SHA, grants read-only repository access, and cancels an older run when a newer run targets the same ref.
