# Segment Export / Import / Delete-all Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the user export all skip segments to a JSON file, import such a file (merge or replace), and delete all segments, from the Android settings page, with or without active playback.

**Architecture:** Pure, unit-tested logic (file format, parsing/validation, merge) lives in a new `SegmentTransfer` object. A thin `SegmentBackup` object applies it to `SegmentStore` (Paper). New `AbsSegments` plugin methods drive the Android document picker (Storage Access Framework) and call the loaded episode's `SegmentSkipManager` to reload. A small marked block on `pages/settings.vue` exposes three actions.

**Tech Stack:** Kotlin, Paper DB, Jackson (already used by `AbsSegments`), Capacitor 7 plugin API (`startActivityForResult` + `@ActivityCallback`), Nuxt 2 / Vue 2, `@capacitor/dialog`, JUnit 4.

**Spec:** `docs/superpowers/specs/2026-12-05-segment-export-import-design.md` (base feature: `docs/superpowers/specs/2026-12-05-local-segment-skip-design.md`)

## Global Constraints

- Android only; the web plugin stub stays a no-op; the settings block is hidden on iOS (`v-if="!isiOS"`).
- Everything in the repo is English (code, comments, docs, commits, base strings); German goes in `strings/de.json`. Keep both string files in case-sensitive ASCII key order. No personal data anywhere.
- Upstream-friendly: new code in new files; edits to existing files are minimal and marked `// segment-skip` (Kotlin/JS) or `<!-- segment-skip -->` (Vue template).
- No network, no new permissions: file access only through the system document dialogs.
- File format: `{"format":"abs-skip-segments","version":1,"exportedAt":<epoch ms>,"episodes":{"server:<libraryItemId>:<episodeId>":[{"id","startMs","endMs","createdAt"}]}}`. Only `server:` keys are exported.
- Merge never deletes or edits existing segments. **Replace = delete ALL segments (including `local:`) + import.** Delete-all removes everything including `local:`. Replace and Delete-all both need an explicit, unmissable confirmation naming that every segment of every episode is lost and that this cannot be undone.
- Nothing is written before the file is fully validated.
- Run Gradle inside the project's nix dev shell: `cd android && ./gradlew testDebugUnitTest assembleDebug`.

## Review Focus

1. **Non-matching file** (random JSON, empty file, binary, wrong `format`, newer `version`): rejected with a message, storage untouched. Task 1 tests + Task 6 checklist.
2. **Replace with a file that has no usable segments** (all entries invalid, or a file exported with 0 segments): must not wipe the user's data; `parse` returns `NO_USABLE_SEGMENTS`. Task 1 test.
3. **Re-importing the same file in merge mode**: no duplicates, nothing changes. Task 1 test.
4. **Picker cancelled** (back button) at export, file pick, or confirmation: no change, no error toast. Task 4 + Task 6 checklist.
5. **Import/replace/delete while an episode is loaded**: the editor and notice update; playback does not jump even if the playhead lies inside a newly imported segment. Task 3 + Task 6 checklist.

---

### Task 1: Transfer logic (format, parse, merge)

**Files:**
- Create: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentTransfer.kt`
- Test: `android/app/src/test/java/com/audiobookshelf/app/segments/SegmentTransferTest.kt`

**Interfaces:**
- Consumes: `SkipSegment`, `SegmentLogic.normalize(startMs, endMs, durationMs): Pair<Long,Long>?` (use `durationMs = 0`), `SegmentLogic.MIN_SEGMENT_MS`.
- Produces (`object SegmentTransfer`):
  - `const val FORMAT = "abs-skip-segments"`, `const val VERSION = 1`
  - `data class ExportResult(val json: String, val episodes: Int, val segments: Int, val skippedLocalEpisodes: Int)`
  - `fun buildExport(all: Map<String, List<SkipSegment>>, exportedAtMs: Long): ExportResult` — only non-empty `server:` keys; `local:` keys with segments count toward `skippedLocalEpisodes`.
  - `enum class FailureReason { NOT_JSON, WRONG_FORMAT, UNSUPPORTED_VERSION, NO_USABLE_SEGMENTS }`
  - `sealed class ParseResult { data class Ok(val episodes: Map<String, List<SkipSegment>>, val invalidCount: Int) : ParseResult(); data class Failure(val reason: FailureReason) : ParseResult() }`
  - `fun parse(json: String, nowMs: Long, newId: () -> String = { UUID.randomUUID().toString() }): ParseResult`
  - `data class MergeResult(val segments: List<SkipSegment>, val added: Int, val skipped: Int)`
  - `fun merge(existing: List<SkipSegment>, imported: List<SkipSegment>, newId: () -> String = { UUID.randomUUID().toString() }): MergeResult`

- [ ] **Step 1: Write failing tests** in `SegmentTransferTest` (JUnit 4, same style as `SegmentLogicTest`; build segments with a helper `seg(id, s, e)`). One test per line, with these assertions:
  - `export_onlyServerKeys`: input has `server:a:b` (2 segments) and `local:x:y` (1 segment) and `server:c:d` (empty list) → `episodes == 1`, `segments == 2`, `skippedLocalEpisodes == 1`, and the JSON contains `"format":"abs-skip-segments"` and `"version":1` and not `local:`.
  - `roundTrip_exportThenParse`: `parse(buildExport(m, t).json, 0)` is `Ok` with `episodes == m`'s server part and `invalidCount == 0`.
  - `parse_notJson`, `parse_wrongFormat`, `parse_newerVersion` → `Failure(NOT_JSON / WRONG_FORMAT / UNSUPPORTED_VERSION)`; also empty string → `NOT_JSON`.
  - `parse_dropsInvalidEntries`: entries with `startMs < 0`, `endMs - startMs < 100`, and a `local:` key are dropped; the valid entry stays; `invalidCount` counts dropped entries (a dropped `local:` key counts its entries).
  - `parse_noUsableSegments`: valid header, all entries invalid → `Failure(NO_USABLE_SEGMENTS)`; valid header with empty `episodes` → same.
  - `parse_repairsMissingFields`: entry without `id` gets `newId()`, without `createdAt` gets `nowMs`.
  - `parse_duplicateIdsInFileGetFreshIds`: two entries with the same id → ids unique afterwards.
  - `merge_addsDisjoint`: existing `[10_000–20_000]` + imported `[30_000–40_000]` → 2 segments, `added == 1`, `skipped == 0`.
  - `merge_skipsFullyCovered`: imported `[12_000–18_000]` and an exact duplicate are skipped; `added == 0`, `skipped == 2`; existing list unchanged.
  - `merge_addsPartialOverlap`: imported `[15_000–25_000]` vs existing `[10_000–20_000]` is added.
  - `merge_idCollisionGetsFreshId`: imported segment with an existing id gets `newId()`; existing segment untouched.
  - `merge_idempotent`: `merge(merge(e, i).segments, i)` yields `added == 0` and the same list.
  - `merge_sortedByStart`: result is sorted by `startMs`.
- [ ] **Step 2: Run to verify failure.** Run: `cd android && ./gradlew testDebugUnitTest --tests '*SegmentTransferTest*'`. Expected: FAIL (compilation: `SegmentTransfer` undefined).
- [ ] **Step 3: Implement `SegmentTransfer` as specified.** Use Jackson (`jacksonObjectMapper().readTree`) for parsing so malformed input maps to `NOT_JSON`/`WRONG_FORMAT` and never throws; missing/mistyped fields on an entry count as invalid unless it is only `id` or `createdAt` (repaired). An imported segment is "covered" if any segment of `existing` or already accepted from `imported` has `startMs <= s.startMs && endMs >= s.endMs`.
- [ ] **Step 4: Run to verify pass.** Same command. Expected: all PASS; then `./gradlew testDebugUnitTest` for the whole suite, PASS.
- [ ] **Step 5: Commit.** `git add android/app/src/main/java/com/audiobookshelf/app/segments/SegmentTransfer.kt android/app/src/test/java/com/audiobookshelf/app/segments/SegmentTransferTest.kt && git commit -m "feat(segments): export/import file format, parsing and merge logic"`

---

### Task 2: Store-wide access and backup operations

**Files:**
- Modify: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentStore.kt`
- Create: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentBackup.kt`

**Interfaces:**
- Consumes: Task 1's `SegmentTransfer`.
- Produces:
  - `SegmentStore.getAll(): Map<String, List<SkipSegment>>` (via `Paper.book(BOOK).allKeys`, each through `get`), `SegmentStore.clearAll()` (`Paper.book(BOOK).destroy()`).
  - `object SegmentBackup`:
    - `fun export(): SegmentTransfer.ExportResult` — `buildExport(SegmentStore.getAll(), System.currentTimeMillis())`.
    - `data class ImportSummary(val episodes: Int, val added: Int, val skipped: Int)`
    - `enum class ImportMode { MERGE, REPLACE }`
    - `fun applyImport(parsed: SegmentTransfer.ParseResult.Ok, mode: ImportMode): ImportSummary` — MERGE: per key `SegmentTransfer.merge(SegmentStore.get(key), imported)` then `SegmentStore.put`; REPLACE: `SegmentStore.clearAll()` then `put` each key; `skipped` is 0 in REPLACE.
    - `fun deleteAll()` — `SegmentStore.clearAll()`.

- [ ] **Step 1: Implement** the two files as above. Paper cannot run in plain unit tests, so there is no test here; correctness of the logic is covered by Task 1, and the whole path by Task 6.
- [ ] **Step 2: Build.** Run: `cd android && ./gradlew assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Commit.** `git add android/app/src/main/java/com/audiobookshelf/app/segments/SegmentStore.kt android/app/src/main/java/com/audiobookshelf/app/segments/SegmentBackup.kt && git commit -m "feat(segments): store-wide export, import and delete-all operations"`

---

### Task 3: Manager reloads after store-wide changes

**Files:**
- Modify: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentLogic.kt`
- Modify: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentSkipManager.kt`
- Test: `android/app/src/test/java/com/audiobookshelf/app/segments/SegmentLogicTest.kt`

**Interfaces:**
- Produces:
  - `SegmentLogic.idsAt(segments: List<SkipSegment>, posMs: Long): List<String>` — ids of all segments with `startMs <= posMs < endMs`.
  - `SegmentSkipManager.reloadFromStore()` — main-thread only. No-op when `key == null`. Otherwise reloads `segments` from `SegmentStore.get(key)`, ends an active preview (restore), clears `lastSkipped`, replaces `suppressed` with `SegmentLogic.idsAt(segments, service.getCurrentTime())`, calls `schedule()` (already gated by `isActive`, so an inactive session shows data but never skips), then emits `onSegmentsChanged` and `emitInside()`. Works whether or not the session is active/accurate.

- [ ] **Step 1: Write failing test** in `SegmentLogicTest`: `idsAt_returnsAllContaining` with segments `a 10_000–20_000`, `b 15_000–30_000`, `c 40_000–50_000`: `idsAt(s, 16_000) == listOf("a","b")`, `idsAt(s, 20_000) == listOf("b")`, `idsAt(s, 35_000)` is empty.
- [ ] **Step 2: Run to verify failure.** `cd android && ./gradlew testDebugUnitTest --tests '*SegmentLogicTest*'`. Expected: FAIL (`idsAt` undefined).
- [ ] **Step 3: Implement `idsAt`** in `SegmentLogic`.
- [ ] **Step 4: Run to verify pass.** Same command. Expected: PASS.
- [ ] **Step 5: Implement `reloadFromStore()`** in `SegmentSkipManager`. Extract the part of `changed(...)` after persisting only if it avoids duplication; otherwise keep the new method self-contained. Mark any edit to the existing `changed` with `// segment-skip`.
- [ ] **Step 6: Build and run all unit tests.** `cd android && ./gradlew testDebugUnitTest assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 7: Commit.** `git add android/app/src/main/java/com/audiobookshelf/app/segments && git add android/app/src/test && git commit -m "feat(segments): manager reloads segments after store-wide changes"`

---

### Task 4: Plugin methods (file dialogs)

**Files:**
- Modify: `android/app/src/main/java/com/audiobookshelf/app/plugins/AbsSegments.kt`

**Interfaces:**
- Consumes: `SegmentBackup`, `SegmentTransfer`, `SegmentSkipManager.reloadFromStore()`.
- Produces (Capacitor methods; none use `withManager`, so they work without a ready player; after any store change they reload the manager only if `mainActivity.isPlayerNotificationServiceInitialized()`, posted on the main thread):
  - `exportSegments()` → resolves `{ cancelled: true }` or `{ episodes, segments, skippedLocalEpisodes }`; always starts (an export with 0 segments still writes a valid file with an empty `episodes` object; the result then has `segments == 0`) `Intent.ACTION_CREATE_DOCUMENT` (`application/json`, default name `skip-segments-<yyyy-MM-dd>.json`) via `startActivityForResult(call, intent, "exportSegmentsResult")`; the `@ActivityCallback` writes the JSON with `contentResolver.openOutputStream(uri, "wt")`. Rejects `"write_failed"` on IOException and `"no_file_provider"` if the intent cannot be resolved.
  - `pickImportFile()` → starts `Intent.ACTION_OPEN_DOCUMENT` (`*/*`, category OPENABLE) via `startActivityForResult`; callback reads the file fully into a string, runs `SegmentTransfer.parse(json, now)`. Keeps the `ParseResult.Ok` in a private field `pendingImport`. Resolves `{ cancelled: true }` or `{ episodes, segments, invalid }`. Rejects with the lowercase `FailureReason` name (e.g. `"wrong_format"`, `"no_usable_segments"`), `"read_failed"`, or `"no_file_provider"`; a rejection clears `pendingImport`.
  - `applyImport({ mode: "merge" | "replace" })` → applies `pendingImport` through `SegmentBackup.applyImport`, clears `pendingImport`, resolves `{ episodes, added, skipped }`; rejects `"no_pending_import"` if nothing was picked or `mode` is invalid.
  - `deleteAllSegments()` → `SegmentBackup.deleteAll()`, resolves empty.

- [ ] **Step 1: Implement** the four methods. File I/O off the main thread is not required (small files).
- [ ] **Step 2: Build.** `cd android && ./gradlew assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Commit.** `git add android/app/src/main/java/com/audiobookshelf/app/plugins/AbsSegments.kt && git commit -m "feat(segments): plugin methods for export, import and delete-all"`

---

### Task 5: JS plugin wrapper, strings, settings UI

**Files:**
- Modify: `plugins/capacitor/AbsSegments.js` (web stub no-ops for `exportSegments`, `pickImportFile`, `applyImport`, `deleteAllSegments`, each resolving `{ cancelled: true }`/`{}`)
- Modify: `pages/settings.vue` (one `<!-- segment-skip -->` block after the index-seeking toggles, `v-if="!isiOS"`, plus methods marked `// segment-skip`)
- Modify: `strings/en-us.json`, `strings/de.json`

**Interfaces:**
- Consumes: Task 4's plugin methods and rejection codes.
- Produces: UI behavior:
  - Section header "Segment backup" with three buttons: Export, Import, Delete all segments.
  - **Export:** toast with result (`"<n> segments from <m> episodes exported"`), plus a second line when `skippedLocalEpisodes > 0` ("<k> episodes without a server link were not exported"). When `segments == 0` show an info toast "No segments yet; an empty file was exported" instead. `cancelled` → silent.
  - **Import:** call `pickImportFile`; on `cancelled` stay silent; on rejection show a toast mapped from the code (`wrong_format`/`not_json` → "This file is not a segment export", `unsupported_version` → "This file was made by a newer app version", `no_usable_segments` → "The file contains no usable segments", others → generic "Could not read the file"). On success show a dialog with the file's content (`<n> segments in <m> episodes, <i> invalid entries ignored`) letting the user choose Merge (default), Replace, or Cancel; the mechanism (existing `modals-dialog` list or two chained `Dialog.confirm`s) is the implementer's choice, provided Cancel leaves everything untouched. **Replace** then shows the strong confirmation (see below). Finish with a result toast: merge `"<added> segments added, <skipped> already present"`, replace `"<added> segments imported"`.
  - **Delete all:** `Dialog.confirm` with the strong confirmation; on yes call `deleteAllSegments` and toast "All segments deleted".
  - **Strong confirmation text** (shared by Replace and Delete all, with the lead sentence differing): states that *all segments of all episodes, including ones that are not in the file or that cannot be exported, will be deleted* and *this cannot be undone*. Use a destructive-looking title ("Delete all segments?" / "Replace all segments?").
  - String keys use the repo's conventions (`Button…`, `Header…`, `Label…`, `Message…`, `Toast…`) and exist in both `en-us.json` and `de.json`.

- [ ] **Step 1: Add strings** (English and German), sorted.
- [ ] **Step 2: Extend the plugin wrapper** and web stub.
- [ ] **Step 3: Add the settings block and methods** as above.
- [ ] **Step 4: Verify.** Run `npm run lint` if the project defines it, plus `cd android && ./gradlew assembleDebug` (which bundles the web assets as in the previous milestone's workflow; follow the build/sync steps in `docs/superpowers/plans/2026-12-05-local-segment-skip.md`, Task 9). Expected: build succeeds; JSON files parse.
- [ ] **Step 5: Commit.** `git add plugins/capacitor/AbsSegments.js pages/settings.vue strings && git commit -m "feat(segments): settings UI for export, import and delete-all"`

---

### Task 6: On-device verification and docs

**Files:**
- Modify: `docs/superpowers/plans/2026-12-05-segment-export-import.md` (add a "Status" section with results)
- Modify: `docs/superpowers/specs/2026-12-05-local-segment-skip-design.md` (remove "No export/import" from Non-goals and Design calls; point to the new spec)

- [ ] **Step 1: Install the debug build over adb** (package `com.audiobookshelf.app.debug`) and run this checklist with the user; record each result in the Status section:
  1. Mark segments in two downloaded episodes; export; the saved file contains `server:` keys only and the dialog reports counts.
  2. Delete all (confirmation is explicit); marker/segments gone in both episodes; cancel at the confirmation changes nothing.
  3. Import the file in **merge** mode; segments return; import again: "0 added".
  4. Add an extra segment, import in **replace** mode (strong confirmation): extra segment is gone, file's segments are back.
  5. Clear app data (or reinstall), re-login, re-download an episode, import: segments apply to that episode.
  6. Import a random JSON file, an empty file, and a non-JSON file: clear message, nothing changes. Cancel the picker at every step: no toast, no change.
  7. Start playback of an episode with segments, then import a file whose segment contains the current position: no jump, notice shows the Skip button; the segments modal updates.
  8. Same with an episode that is inactive (inaccurate seeking): modal shows imported data, nothing is skipped.
- [ ] **Step 2: Fix findings** (each as its own commit with a regression test where the logic is pure).
- [ ] **Step 3: Update the docs** listed above and commit: `git commit -am "docs(segments): record export/import results"`.
