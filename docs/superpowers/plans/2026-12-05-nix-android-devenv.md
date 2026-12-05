# Nix Android Dev Environment Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A `flake.nix` whose `nix develop` shell can build and install the Android app (Nuxt 2 + Capacitor 7 + Gradle) and debug over USB, with no extra system packages.

**Architecture:** One flake pinning nixpkgs; devShell = Node + JDK 17 + `androidenv.composeAndroidPackages` SDK (read-only store path). `shellHook` exports `ANDROID_HOME`/`JAVA_HOME` and keeps `android/local.properties` in sync. Emulator and Android Studio are opt-in extras, not in the default shell.

**Tech Stack:** Nix flakes, nixpkgs `androidenv`, Node, JDK 17, Gradle wrapper 8.11.1 (downloaded by wrapper), AGP 8.8.2.

**Spec:** `docs/superpowers/specs/2026-12-05-nix-android-devenv-design.md`

## Global Constraints

- Android only; no iOS/CocoaPods/Xcode.
- No additional apt/system packages; host is Ubuntu (non-NixOS), `x86_64-linux`, Nix 2.18.1, flakes enabled.
- compileSdk/targetSdk 36, minSdk 24; AGP 8.8.2 (default build-tools 35.0.0); Gradle 8.11.1 via wrapper; Kotlin 2.1.0; `jvmToolchain(17)` → JDK 17.
- SDK is unfree: set `config.allowUnfree = true` and `config.android_sdk.accept_license = true`.
- Shell's `adb` (Nix platform-tools) must precede apt `adb` in `PATH`; do not touch system adb/udev.
- Emulator and Android Studio off by default.
- **Deviation from spec (builder's call, verified):** spec says Node 20, but `nodejs_20` is removed from current nixpkgs (EOL 2026-04-30; eval error). Use `nodejs_22` plus `NODE_OPTIONS=--openssl-legacy-provider` (Nuxt 2 / webpack 4). If Task 2 shows Nuxt 2 does not build on Node 22, fall back to pinning an older nixpkgs input that still has `nodejs_20` (e.g. `nixos-25.11`) for Node only, and tell the user.
- Verified already: nixpkgs (rev 478c8314…) evaluates `composeAndroidPackages { platformVersions = ["36"]; buildToolsVersions = ["35.0.0" "36.0.0"]; }`; `jdk17` = 17.0.21.1.

## Review Focus

- Shell entered from a subdirectory (e.g. `cd android && nix develop`) must still write `local.properties` in `<repo>/android/`, not in the cwd.
- An existing `android/local.properties` with a stale/other `sdk.dir` (e.g. old store path after `nix flake update`, or an Android Studio path) must be corrected, and other lines in it preserved.
- Re-entering the shell repeatedly must not change `local.properties` again (idempotent; no git noise — file is already ignored by `android/.gitignore`).
- Apt `adb` server already running when entering the shell: `adb devices` in the shell must still work (server restart is accepted).
- Phone attached but `adb devices` shows `no permissions`/`unauthorized`: documented how to tell udev/auth issues from env issues.
- First Gradle run needs network (wrapper, Maven, aapt2); documented, not a bug.

---

### Task 1: Flake with default devShell

**Files:**
- Create: `flake.nix`, `flake.lock` (generated), `.envrc` (`use flake`)
- Modify: `.gitignore` (add `.direnv/`)

**Interfaces:**
- Produces: `devShells.x86_64-linux.default`. In-shell env: `ANDROID_HOME`, `ANDROID_SDK_ROOT` (= `${androidsdk}/libexec/android-sdk`), `JAVA_HOME` (= `jdk17.home`), `NODE_OPTIONS=--openssl-legacy-provider`; `PATH` has `node`, `npm`, `java`, `adb` (from SDK platform-tools, ahead of `/usr/bin`). `shellHook` syncs `android/local.properties`.

- [ ] **Step 1: Write `flake.nix`** with inputs `nixpkgs` (unstable) and `flake-utils`-free single-system output for `x86_64-linux`. Pkgs imported with the unfree/license config from Global Constraints. SDK via `androidenv.composeAndroidPackages { platformVersions = ["36"]; buildToolsVersions = ["35.0.0"]; includeEmulator = false; includeSystemImages = false; }` (add `"36.0.0"` build-tools only if Task 2 shows Gradle asks for it). Top-of-file `let` has `withEmulator = false;` toggle (used in Task 3).
- [ ] **Step 2: Write the `shellHook`** as a small shell function: resolve repo root via `git rev-parse --show-toplevel` (fallback `$PWD`), then in `$root/android/local.properties` set the line `sdk.dir=$ANDROID_HOME` — replace an existing `sdk.dir=` line, append if absent, leave other lines, create file if missing, write only if content would change.
- [ ] **Step 3: Generate lock and enter shell**

Run: `nix develop -c bash -c 'node -v; java -version 2>&1 | head -1; which adb; adb version | head -1; echo $ANDROID_HOME; ls $ANDROID_HOME; cat android/local.properties'`
Expected: Node v22.x, `openjdk version "17.…"`, adb path under `/nix/store/…platform-tools…`, a `build-tools/35.0.0` and `platforms/android-36` listing, and `sdk.dir=/nix/store/…/libexec/android-sdk`.

- [ ] **Step 4: Check the Review Focus shell cases**

Run: `cd android && nix develop -c true && cd .. && git status --short`; then put `sdk.dir=/home/x/old` plus a `foo=bar` line into `android/local.properties`, run `nix develop -c cat android/local.properties`, run it twice and compare mtime/content.
Expected: no `android/android/local.properties`; `sdk.dir` corrected, `foo=bar` kept; second run leaves file unchanged; `git status` shows only new files (flake.nix, flake.lock, .envrc, .gitignore, docs).

- [ ] **Step 5: Commit** `flake.nix flake.lock .envrc .gitignore` — "feat: add nix dev shell for android".

### Task 2: Prove the build works in the shell

**Files:** none (verification; fix `flake.nix` if something is missing)

**Interfaces:**
- Consumes: the devShell from Task 1.

- [ ] **Step 1: Install and generate web app**

Run: `nix develop -c bash -c 'npm ci && npm run sync'`
Expected: exit 0; `android/app/src/main/assets/public/` populated (Nuxt generate + `cap sync`). If it fails with an OpenSSL error or other Node-22 incompatibility, apply the Node fallback from Global Constraints.

- [ ] **Step 2: Assemble debug APK**

Run: `nix develop -c bash -c 'cd android && ./gradlew assembleDebug'`
Expected: `BUILD SUCCESSFUL`; `android/app/build/outputs/apk/debug/*.apk` exists. If AGP complains about a missing build-tools/platform/license, add exactly that version to `composeAndroidPackages` in `flake.nix` and rerun (no `sdkmanager`, SDK stays read-only).

- [ ] **Step 3: Commit** any `flake.nix`/`flake.lock` fixes — "fix: adjust sdk packages for gradle build" (skip if nothing changed).

### Task 3: Device debugging, optional extras, docs

**Files:**
- Modify: `flake.nix` (emulator toggle behavior, `apps.studio`), `readme.md` (new section "Nix dev environment (Android)")

**Interfaces:**
- Consumes: `withEmulator` toggle from Task 1. Produces: `apps.x86_64-linux.studio` (`nix run .#studio`, `pkgs.android-studio`).

- [ ] **Step 1: Wire the toggle**: when `withEmulator = true`, `composeAndroidPackages` gets `includeEmulator = true`, `includeSystemImages = true`, `systemImageTypes = ["google_apis"]`, `abiVersions = ["x86_64"]`, and `platformVersions` system image for API 36 (check it exists; if not use the newest available and say so in the readme). Default stays `false`; verify the default shell still evaluates after the change.
- [ ] **Step 2: Add `apps.studio`** exposing `android-studio` from the same pkgs set; verify with `nix eval .#apps.x86_64-linux.studio.program` (do not launch/download it).
- [ ] **Step 3: Write the readme section**: `nix develop` (or direnv), `npm ci`, `npm run sync`, `cd android && ./gradlew installDebug`; USB debugging checklist (developer options + USB debugging on phone, user in `plugdev`, `adb devices` → authorize prompt on phone; `no permissions` = udev/group issue, `unauthorized` = accept the phone prompt); the apt-vs-Nix adb restart note; first build needs network; emulator toggle and `nix run .#studio` as optional; Node 22 deviation note.
- [ ] **Step 4: Real-device check (needs the user's phone)**

Run: `nix develop -c bash -c 'adb devices && cd android && ./gradlew installDebug'`
Expected: device listed as `device`; `Installed on 1 device`; app launches on the phone. Ask the user to plug in the phone and confirm; if unavailable, report this step as not verified.

- [ ] **Step 5: Commit** `flake.nix readme.md` — "docs: document nix android dev environment".
