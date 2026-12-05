# Segment export / import / clear-all: design

Follow-up to `2026-12-05-local-segment-skip-design.md`, which lists export/import as an out-of-scope, planned follow-up.

## Intent and why

The user marks sponsor segments once per podcast episode and wants them skipped on every later listen. Segments live only in on-device storage (`SegmentStore`, Paper book `skipSegments`), so they are lost on reinstall, data wipe, or device change. Export/import fixes that. Sharing the file with other people is a nice side effect, not a driver. The user mostly listens to downloaded episodes.

A global "delete all segments" action is added in the same milestone as cleanup: after a failed import, or after test segments were set on many episodes.

## Goals

- Export all segments to a JSON file the user saves or shares via the Android system dialogs.
- Import such a file with two modes: **merge** (default) and **replace**.
- A global "Delete all segments" action in Settings, with a confirmation dialog.
- All three work without active playback.
- Imported or deleted data is reflected immediately if an episode is currently loaded in the player.

## Non-goals

- No server upload, sync, or cloud backup. No automatic or scheduled backup.
- No per-episode export or share button (possible later extra).
- No iOS, no web (the web plugin stub stays a no-op).
- No export of `local:` keys (see below). No server address in the file; no cross-server mapping.

## Anti-goals

- An import that silently destroys existing segments in merge mode, or a corrupt or foreign file that writes anything at all. Validation happens fully before any write.
- Broad refactors of upstream files; keep changes inside the segment code plus a small settings-page block marked `// segment-skip`.

## Constraints from the code

- Storage key (`SegmentLogic.segmentKey`) is `server:<libraryItemId>:<episodeId>` or `local:<localLibraryItemId>:<localEpisodeId>`. Downloaded episodes carry the server ids (`LocalLibraryItem.libraryItemId`, `PodcastEpisode.serverEpisodeId`), so they already store under stable `server:` keys. `local:` keys exist only for items with no server link (e.g. folder-scanned) and are regenerated per install, so they are meaningless after a reinstall.
- `SkipSegment` is `{id, startMs, endMs, createdAt}`. `SegmentLogic.normalize` enforces `MIN_SEGMENT_MS` and non-negative start.
- `AbsSegments.kt` currently routes every call through `withManager`, which rejects when the player is not ready. Export/import/clear-all must not.
- `SegmentSkipManager` holds the current episode's segments in memory (`segments`, `key`). Changes to the store while an episode is loaded must reach it. Segments change events go out via `SegmentEvents.onSegmentsChanged`.
- Paper's `Paper.book(BOOK).allKeys` can list all stored keys.
- No existing file picker / share code in the app other than `FileProvider` (declared in the manifest) and `MainActivity.onActivityResult` for a storage helper.

## Approaches considered

1. **JSON file via Android system dialogs (chosen).** Export writes a `.json` through the "save as" document dialog (or share sheet); import opens the system file picker. Covers reinstall, device change, and sharing; no new permissions, no server.
2. Automatic backup to a fixed folder. Convenient but needs storage access that survives a reinstall only with extra folder permissions, and is poor for sharing.
3. Clipboard text. Smallest, but unwieldy for many episodes.

The user chose approach 1, merge as the default import mode, and replace as a second mode.

## Design

### File format

```
{
  "format": "abs-skip-segments",
  "version": 1,
  "exportedAt": <epoch ms>,
  "episodes": {
    "server:<libraryItemId>:<episodeId>": [ {"id", "startMs", "endMs", "createdAt"}, ... ]
  }
}
```

Only `server:` keys are exported. The summary shown after export says how many episodes and segments were written and how many `local:` episodes were skipped.

### Import

1. Read and parse the picked file. Reject anything whose `format`/`version` is wrong or whose structure is invalid, with a clear message, before touching storage.
2. Drop individual entries that fail validation (`SegmentLogic.normalize`-style: non-negative start, `end - start >= MIN_SEGMENT_MS`; keys must start with `server:`); count them as skipped.
3. **Merge mode:** for each episode, add imported segments to the existing list. The app itself allows overlapping segments (`add`/`update` only normalize), so merge does not forbid overlap either. An imported segment is skipped only if an existing segment of the same episode already fully covers it (this makes re-importing the same file idempotent and keeps the user's adjusted versions). Partially overlapping segments are added. Existing segments are never changed or removed. Imported ids that collide with existing ids get a fresh id.
4. **Replace mode:** after the confirmation dialog, ALL stored segments, including `local:` ones, are deleted and replaced by the file's content. Replace is equivalent to "Delete all" followed by importing the file. Its warning and confirmation must be as explicit as the one for "Delete all" (it states that every segment of every episode is lost, including ones the file cannot contain, and that this cannot be undone). Validation (steps 1 and 2) must succeed first, so a broken file never wipes data.
5. Result summary to the user: episodes and segments added, skipped as overlapping or invalid.

Both modes are offered as two buttons or a choice after picking the file (the builder decides; replace always asks for confirmation).

### Delete all

A button in Settings, with a confirmation dialog stating that all segments of all episodes are deleted and that this cannot be undone. Implemented as clearing the whole `skipSegments` Paper book, including `local:` keys; the dialog says so.

### Where it lives

- Kotlin: `SegmentStore` gains `allKeys()` and `clearAll()`; pure parsing/validation/merge logic goes into `SegmentLogic` (or a new pure class next to it) so it is unit-tested like the existing code. `AbsSegments.kt` gets methods for export, import (with mode), and clear-all that work without a ready player. File access uses the Android document picker / create-document intent (Storage Access Framework) or the share sheet; exact mechanism and activity-result wiring are left to the builder.
- Parsing strictness (builder-check calls): a `version` higher than supported is rejected; entries missing `id` get a fresh id, missing `createdAt` gets the import time; duplicate ids inside the file get fresh ids; no upper bound on `endMs` (the duration of unloaded episodes is unknown). The whole file is read into memory, no size limit.
- File access: Storage Access Framework create-document for export and open-document for import; if no provider is available, show a plain error (no fallback).
- The settings block is shown on Android only (not iOS) and does not depend on a server connection or a loaded player.
- After any store-wide change, the loaded episode's `SegmentSkipManager` reloads its segments from the store and emits `onSegmentsChanged` (this happens even when the session is inactive (inaccurate seeking), so the editor shows current data while nothing is skipped; if the playhead sits inside a newly imported segment, that segment is added to the manager's `suppressed` set so playback is not interrupted and no jump happens; editing semantics from the base spec apply: no jump on change).
- JS: `plugins/capacitor/AbsSegments.js` (web stub no-ops) and a small block in `pages/settings.vue`, marked `// segment-skip`, with strings in `strings/en-us.json`.

## Left to the builder

- Exact plugin method names, SAF mechanism, result payloads, UI wording and layout of the settings block, how the two import modes are presented.
- Unit tests for parse/validate/merge, plus an on-device check list in the plan (export, uninstall/reinstall-or-clear-data, import merge and replace, import while an episode is playing, corrupt file, delete all).

## Decisions made without the user (calls)

- Format `abs-skip-segments` v1 and only `server:` keys exported.
- Merge skips overlapping segments instead of fixing them up.
- Delete-all lives in Settings and confirms before deleting.
- Merge: skip only fully covered imported segments (see Import).
- Replace and delete-all both remove everything, including `local:` keys, with equally explicit confirmations (confirmed by the user).
