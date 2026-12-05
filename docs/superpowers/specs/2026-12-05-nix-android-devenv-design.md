# Nix dev environment for Android (design)

## Intent
Reproducible Android-only dev environment for this repo (Nuxt 2 + Capacitor 7 + Kotlin/Gradle) via a Nix flake, with no additional system packages. Host is Ubuntu/Debian (not NixOS), Nix 2.18 with flakes enabled. Workflow is CLI only (`npm`, `npx cap`, `./gradlew`), plus USB debugging on a real device.

## Goals
- `nix develop` yields: Node 20, JDK 17, Android SDK (compileSdk/platform 36, matching build-tools, platform-tools), `ANDROID_HOME`/`ANDROID_SDK_ROOT` set, `JAVA_HOME` set.
- `npm install`, `npm run sync`, `cd android && ./gradlew assembleDebug` and `installDebug` work.
- USB debugging works. The shell's `adb` (from the Nix SDK) comes first in `PATH`; the apt `adb` stays untouched outside the shell. An adb server restart on switching between the two is accepted.
- `android/local.properties` (`sdk.dir=...`) is generated on shell entry if missing. It is already git-ignored (verify).

## Non-goals
- iOS, CocoaPods, Xcode.
- Android Studio in the default shell.
- NixOS-specific workarounds (aapt2 override etc.); not needed on Ubuntu.

## Anti-goals
- Anything requiring a writable/mutable SDK (`sdkmanager` installs) or extra apt packages.
- Touching or breaking the user's system `adb`/udev setup.

## Constraints
- Versions come from the repo: AGP 8.8.2, Gradle 8.11.1 (wrapper downloads it itself), Kotlin 2.1.0, `jvmToolchain(17)`, compileSdk/targetSdk 36, minSdk 24, Node 20 (readme + CI; CI uses JDK 21 but the toolchain requires 17).
- Android SDK is unfree: flake must set `android_sdk.accept_license = true` and `allowUnfree` for the used pkgs.
- User's existing Android Studio at `~/Android/android-studio` is to be deleted by the user; not our concern.

## Amendments found during implementation
- `nodejs_20` is gone from nixpkgs (EOL) → Node 22 + `NODE_OPTIONS=--openssl-legacy-provider`; Nuxt 2 builds fine on it.
- Capacitor 7 compiles with Java release 21 → `JAVA_HOME` is JDK 21; JDK 17 is exposed via `-Dorg.gradle.java.installations.paths` for `jvmToolchain(17)`.

## Approaches considered
- **A. nixpkgs `androidenv.composeAndroidPackages` in a flake (chosen).** No extra inputs; trade-off: SDK versions in nixpkgs may lag.
- B. `android-nixpkgs` (tadfisher): fresher SDK, but extra community input. Fallback only if A cannot provide platform 36.
- C. `shell.nix` + `sdkmanager` into a writable dir: not reproducible; rejected.

## Decisions
- Flake files: `flake.nix` + `flake.lock` at repo root; `.envrc` with `use flake` is optional (builder's call, harmless if added).
- Optional pieces, off by default: emulator + system image (toggle in flake; needs KVM, unfree); `nix run .#studio` output exposing `android-studio` from nixpkgs.
- Exact build-tools / platform versions: pick what the project's Gradle config needs and nixpkgs provides (AGP 8.8.2 defaults to build-tools 35.0.0; verify against what Gradle actually requests).

## Left to the builder
- Concrete SDK package set and version pins; verifying that nixpkgs ships platform 36 (else fall back to approach B and tell the user).
- `shellHook` details (local.properties generation, `GRADLE_USER_HOME` left at default).
- Verification: run `./gradlew assembleDebug` in the shell and `adb devices` with a connected device.
- Short usage note in `readme.md` or a separate doc.
