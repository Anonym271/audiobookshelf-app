# Local Segment Skip Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the listener mark segments in podcast episodes on Android, fine-tune and preview them, and have them skipped automatically during playback, with all data stored only on the device.

**Architecture:** A new native package `com.audiobookshelf.app.segments` owns storage (Paper book), pure segment logic, and a `SegmentSkipManager`. The manager schedules ExoPlayer `PlayerMessage`s at segment starts/ends and performs skips and previews through one shared code path. A new Capacitor plugin `AbsSegments` exposes it to new Vue components (mark button, notice banner, segments modal). Existing upstream files only get a few hook lines.

**Tech Stack:** Kotlin 2.1, ExoPlayer `com.google.android.exoplayer2` 2.18.7, Paper DB, Capacitor plugin API, Nuxt 2 / Vue 2, vue-toastification, JUnit 4.13.2.

**Spec:** `docs/superpowers/specs/2026-12-05-local-segment-skip-design.md`

## Status (2026-12-05)

- Tasks 1–8 are done on branch `feature/local-segment-skip`, task-reviewed and final-reviewed (Opus), and the review fixes are in. The SDD workspace was deleted; a new run needs a fresh ledger.
- Task 9 (on device) is partly done. Creating and editing segments and both previews work. Two bugs were found and fixed: `a1b16c41` (Capacitor `getLong`) and `06497a2a` (outro end). Skipping was unreliable on VBR MP3 without index seeking; see spec **Amendment 1**.
- Tasks 10–12 are done (run 2, 2026-12-05): `36f02fd2`, `a37e27f4` (fix: `available` stays independent of `accurate`), `e592692e`, `ada5af67`. Task-reviewed, and the amendment range was reviewed as a whole: no Critical/Important findings.
- Task 13 passed on device (2026-12-05): gating, greyed controls and the offline setting behave as specified.
- Task 9 confirmed on device: items 2, 3, 5 (auto-rewind lands at the segment end), 6, 7, 10; manual rewind into a segment shows "Skip"; play/pause inside a segment. Item 8 deliberately left open. Measurement: no audible segment start; skips are precise (no lead constant needed). Found and fixed: the notice covered the progress bar in the fullscreen player (`9199368d`, re-checked on device). Known issue: in the landscape fullscreen player the notice is centred on the screen, not above the player track; accepted for now.
- **Next:** finishing the branch. Nothing is pushed or merged.

## Global Constraints

- Android only; no iOS or web implementation (web plugin is a no-op stub).
- Everything in the repo is English: code, comments, docs, commit messages, UI base strings.
- No personal data in code, docs, or commits.
- Upstream-friendly: new code lives in new files; edits to existing upstream files are minimal hook lines, each marked with a trailing comment `// segment-skip` (Kotlin) or `<!-- segment-skip -->` (Vue templates).
- Nothing is sent to the audiobookshelf server; no new network calls.
- Segment UI only for podcast episodes (`isPodcast` / `session.isPodcastEpisode`).
- Live mark: start = current position − **1000 ms** (not below 0); end = current position.
- Fine-tune steps: **±100 ms** and **±1000 ms**.
- Preview transition context: **5000 ms** before and after.
- Minimum segment length: 100 ms.
- Preview and real skipping use the **same** skip function.
- Cast player: no skip support required; it must not crash (manager is a no-op when `currentPlayer !== mPlayer`).
- Strings: new keys in `strings/en-us.json` (and German in `strings/de.json`), files kept sorted by case-sensitive ASCII key order.

## Review Focus

1. **Auto-rewind on resume lands inside a segment** (pause shortly after a segment, then resume): playback must continue at the segment end, not replay the ad. Covered by Task 4 hook and the device checklist in Task 9.
2. **Session resumed with its saved position inside a segment** (app closed mid-ad): no automatic skip; the "Skip" button is shown. Covered by `onSessionPrepared` in Task 3 and the checklist in Task 9.
3. **Touching / overlapping segments and segments reaching the episode end**: a skip jumps to the end of the whole chain; an outro segment ends the episode normally. Covered by `chainEnd` / `isOutro` tests in Task 1.
4. **Editing a segment while the playhead is inside it or while it is suppressed by Undo**: no jump, suppression reset, notice switches to "Skip". Covered by Task 3 `onSegmentsChanged` and the Task 9 checklist.
5. **Multi-track episodes**: global ms must map to the correct window index and offset for `PlayerMessage`. Covered by `toTrackPosition` tests in Task 1.

---

### Task 1: Segment model and pure logic (with unit test setup)

**Files:**
- Modify: `android/app/build.gradle` (dependencies block: add `testImplementation "junit:junit:$junit_version"`)
- Create: `android/app/src/main/java/com/audiobookshelf/app/segments/SkipSegment.kt`
- Create: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentLogic.kt`
- Test: `android/app/src/test/java/com/audiobookshelf/app/segments/SegmentLogicTest.kt`

**Interfaces:**
- Produces:
  - `data class SkipSegment(var id: String = "", var startMs: Long = 0L, var endMs: Long = 0L, var createdAt: Long = 0L)` (no-arg-constructible for Paper/Kryo and Jackson).
  - `object SegmentLogic` with:
    - `const val MIN_SEGMENT_MS = 100L`, `const val OUTRO_TOLERANCE_MS = 1000L`
    - `fun segmentKey(libraryItemId: String?, episodeId: String?, localLibraryItemId: String?, localEpisodeId: String?): String?`: returns `"server:$libraryItemId:$episodeId"` if both are non-blank, else `"local:$localLibraryItemId:$localEpisodeId"` if both are non-blank, else `null`.
    - `fun normalize(startMs: Long, endMs: Long, durationMs: Long): Pair<Long, Long>?`: clamps start to ≥ 0, clamps end to ≤ duration when `durationMs > 0`, and returns `null` if `end - start < MIN_SEGMENT_MS`.
    - `fun segmentAt(segments: List<SkipSegment>, posMs: Long): SkipSegment?`: the segment with `startMs <= posMs < endMs` (earliest start wins).
    - `fun chainEnd(segments: List<SkipSegment>, from: SkipSegment): Long`: repeatedly extends to `max(end)` of any segment whose `startMs <= currentEnd` and `endMs > currentEnd`.
    - `fun isOutro(endMs: Long, durationMs: Long): Boolean` = `durationMs > 0 && endMs >= durationMs - OUTRO_TOLERANCE_MS`.
    - `fun toTrackPosition(globalMs: Long, trackStartOffsetsMs: List<Long>): Pair<Int, Long>`: last index whose offset ≤ globalMs, and `globalMs - offset`. Empty list → `(0, globalMs)`.

- [ ] **Step 1: Add the JUnit dependency and write the failing tests**

```kotlin
class SegmentLogicTest {
  private fun seg(id: String, s: Long, e: Long) = SkipSegment(id, s, e, 0L)

  @Test fun key_prefersServerIds() = assertEquals("server:li1:ep1", SegmentLogic.segmentKey("li1", "ep1", "local1", "lep1"))
  @Test fun key_fallsBackToLocalIds() = assertEquals("local:local1:lep1", SegmentLogic.segmentKey(null, "ep1", "local1", "lep1"))
  @Test fun key_nullWhenNothingUsable() = assertNull(SegmentLogic.segmentKey(null, null, "", null))

  @Test fun normalize_clampsToEpisode() = assertEquals(0L to 60_000L, SegmentLogic.normalize(-500, 70_000, 60_000))
  @Test fun normalize_rejectsTooShort() = assertNull(SegmentLogic.normalize(1_000, 1_099, 60_000))
  @Test fun normalize_rejectsInverted() = assertNull(SegmentLogic.normalize(5_000, 4_000, 60_000))
  @Test fun normalize_unknownDurationKeepsEnd() = assertEquals(1_000L to 9_000L, SegmentLogic.normalize(1_000, 9_000, 0))

  @Test fun segmentAt_startInclusiveEndExclusive() {
    val s = listOf(seg("a", 10_000, 20_000))
    assertEquals("a", SegmentLogic.segmentAt(s, 10_000)?.id)
    assertNull(SegmentLogic.segmentAt(s, 20_000))
    assertNull(SegmentLogic.segmentAt(s, 9_999))
  }

  @Test fun chainEnd_followsTouchingAndOverlapping() {
    val s = listOf(seg("a", 10_000, 20_000), seg("b", 20_000, 30_000), seg("c", 25_000, 40_000), seg("d", 41_000, 50_000))
    assertEquals(40_000L, SegmentLogic.chainEnd(s, s[0]))
  }
  @Test fun chainEnd_ignoresContainedSegment() {
    val s = listOf(seg("a", 10_000, 30_000), seg("b", 12_000, 15_000))
    assertEquals(30_000L, SegmentLogic.chainEnd(s, s[0]))
  }

  @Test fun isOutro_withinTolerance() {
    assertTrue(SegmentLogic.isOutro(59_000, 60_000))
    assertFalse(SegmentLogic.isOutro(58_999, 60_000))
    assertFalse(SegmentLogic.isOutro(59_000, 0))
  }

  @Test fun toTrackPosition_multiTrack() {
    val offsets = listOf(0L, 100_000L, 250_000L)
    assertEquals(0 to 99_999L, SegmentLogic.toTrackPosition(99_999, offsets))
    assertEquals(1 to 0L, SegmentLogic.toTrackPosition(100_000, offsets))
    assertEquals(2 to 10_000L, SegmentLogic.toTrackPosition(260_000, offsets))
    assertEquals(0 to 5_000L, SegmentLogic.toTrackPosition(5_000, emptyList()))
  }
}
```

- [ ] **Step 2: Run the tests and confirm they fail**

Run (inside the project's nix dev shell): `cd android && ./gradlew testDebugUnitTest --tests '*SegmentLogicTest*'`
Expected: compilation failure (`SegmentLogic` unresolved).

- [ ] **Step 3: Implement `SkipSegment` and `SegmentLogic`** as specified in Interfaces. No Android imports in either file.

- [ ] **Step 4: Run the tests and confirm they pass.** Same command. Expected: all `SegmentLogicTest` tests PASS. The existing `ExampleUnitTest` may run too; it must not fail.

- [ ] **Step 5: Commit**

```bash
git add android/app/build.gradle android/app/src/main/java/com/audiobookshelf/app/segments android/app/src/test/java/com/audiobookshelf/app/segments
git commit -m "feat(segments): add skip segment model and pure logic"
```

---

### Task 2: Segment storage

**Files:**
- Create: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentStore.kt`

**Interfaces:**
- Consumes: `SkipSegment` (Task 1).
- Produces: `object SegmentStore` (Paper book name `"skipSegments"`, key = segment key):
  - `fun get(key: String): List<SkipSegment>`: sorted by `startMs`; empty list when missing or unreadable (catch and log read errors).
  - `fun put(key: String, segments: List<SkipSegment>)`: stores sorted by `startMs`; deletes the key when the list is empty.

Paper is already initialized by `DbManager.initialize` in `PlayerNotificationService.onCreate`. Store an `ArrayList<SkipSegment>` (Kryo-friendly). There are no unit tests because Paper needs a Context; it is covered by the device checklist in Task 9.

- [ ] **Step 1: Implement `SegmentStore`.**
- [ ] **Step 2: Build.** Run: `cd android && ./gradlew assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Commit:** `git commit -m "feat(segments): add on-device segment store"` (add the file).

---

### Task 3: SegmentSkipManager core and player hooks

**Files:**
- Create: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentSkipManager.kt`
- Create: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentEvents.kt`
- Modify: `android/app/src/main/java/com/audiobookshelf/app/player/PlayerNotificationService.kt`. Add a field next to `sleepTimerManager` (~:250, created in `onCreate`). Call `onSessionPrepared` at the end of the ExoPlayer branch of `preparePlayer` (~:563, after `prepare()`). Call `clear()` in `closePlayback` (~:1027).
- Modify: `android/app/src/main/java/com/audiobookshelf/app/player/PlayerListener.kt`. In `onPositionDiscontinuity` (:25), for `DISCONTINUITY_REASON_SEEK`, call `playerNotificationService.segmentSkipManager.onSeek()`.

**Interfaces:**
- Consumes: `SegmentLogic`, `SegmentStore`, and from `PlayerNotificationService`: `mPlayer`, `currentPlayer`, `currentPlaybackSession`, `getCurrentTime()`, `getDuration()`, `seekPlayer(Long)`, `PlaybackSession.getTrackStartOffsetMs(index)`, `isPodcastEpisode`, `libraryItemId`, `episodeId`, `localLibraryItemId`, `localEpisodeId`.
- Produces:
  - `SegmentEvents.kt`: `interface SegmentEventListener { fun onSegmentSkipped(segmentId: String, fromMs: Long, toMs: Long); fun onInsideSegment(segmentId: String?); fun onSegmentsChanged(segments: List<SkipSegment>); fun onPreviewEnded() }` and `object SegmentEvents { @Volatile var listener: SegmentEventListener? = null }`. The plugin sets the listener, which keeps `ClientEventEmitter` untouched.
  - `class SegmentSkipManager(private val service: PlayerNotificationService)`:
    - `fun onSessionPrepared()`: loads segments for the current session's key (none if not a podcast episode, key null, or cast). Then reschedules. If the current position is inside a segment, it emits `onInsideSegment(id)` and does **not** skip.
    - `fun onSeek()`: reschedules. Unless an internal or automatic seek is in progress, it emits `onInsideSegment(id or null)` for the new position. It ends any running preview (Task 5).
    - `fun segments(): List<SkipSegment>`, `fun add(startMs: Long, endMs: Long): SkipSegment?`, `fun update(id: String, startMs: Long, endMs: Long): SkipSegment?`, `fun delete(id: String)`. Each normalizes via `SegmentLogic.normalize(…, getDuration())`, persists, clears suppression, reschedules, and emits `onSegmentsChanged` plus `onInsideSegment` for the current position. None of them seeks.
    - `fun skipCurrent(): Boolean`: if inside a segment, performs the skip (same path as automatic).
    - `fun undoLastSkip(): Boolean`: seeks to the last skipped segment's start (internal seek) and suppresses that segment until its end message fires or a manual seek happens.
    - `fun clear()`: cancels messages and forgets segments and state.
    - Internal `performSkip(segment: SkipSegment)` is **the single skip path**:
      - Compute `to = SegmentLogic.chainEnd(...)`.
      - If `SegmentLogic.isOutro(to, getDuration())`, seek to the end of the last media item (`mPlayer.seekTo(lastIndex, lastItemDurationMs)`, so ExoPlayer reaches `STATE_ENDED` and the normal ended path runs).
      - Otherwise use `service.seekPlayer(to)` inside an internal-seek guard.
      - Then emit `onSegmentSkipped`.

Scheduling: for every segment, create one start message and one end message:

```kotlin
mPlayer.createMessage { _, payload -> handle(payload) }
  .setLooper(Looper.getMainLooper())
  .setPosition(window, offset)          // from SegmentLogic.toTrackPosition(ms, track offsets)
  .setPayload(Marker(segmentId, isStart))
  .setDeleteAfterDelivery(true)
  .send()
```

Keep the returned `PlayerMessage`s and `cancel()` them all on every reschedule. On a start message, skip unless the segment is suppressed. On an end message, clear suppression for that segment and emit `onInsideSegment(null)`. Log via `Log.d("SegmentSkip", …)` with the scheduled ms, the actual `getCurrentTime()` at delivery, and the landing position after the seek; Task 9 uses these logs to measure. Every public method returns early when `service.currentPlayer !== service.mPlayer`.

- [ ] **Step 1: Implement `SegmentEvents.kt` and `SegmentSkipManager` (core only, no preview yet).**
- [ ] **Step 2: Add the hook lines in `PlayerNotificationService` and `PlayerListener`**, each marked `// segment-skip`.
- [ ] **Step 3: Build and run unit tests.** Run: `cd android && ./gradlew testDebugUnitTest assembleDebug`. Expected: BUILD SUCCESSFUL, tests PASS.
- [ ] **Step 4: Commit:** `git commit -m "feat(segments): skip segments natively during playback"`.

---

### Task 4: Automatic rewinds land at the segment end

**Files:**
- Modify: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentSkipManager.kt`
- Modify: `android/app/src/main/java/com/audiobookshelf/app/player/PlayerListener.kt` (auto-rewind block in `onIsPlayingChanged`, ~:64-90)
- Modify: `android/app/src/main/java/com/audiobookshelf/app/managers/SleepTimerManager.kt` (`tryRewindAutoSleepTimer`, :324)

**Interfaces:**
- Produces: `fun SegmentSkipManager.runAutomaticSeek(block: () -> Unit)`. It sets an "automatic seek" flag (so `onSeek` emits nothing) and runs `block`. If the position afterwards is inside a segment, it moves to `chainEnd` via an internal `service.seekPlayer` (no `onSegmentSkipped` event and no outro handling, because a rewind never targets the end).
- Hook: wrap the existing `seekBackward(...)` calls at both places as `segmentSkipManager.runAutomaticSeek { … }` (marked `// segment-skip`).

- [ ] **Step 1: Implement `runAutomaticSeek` and wrap the two calls.**
- [ ] **Step 2: Build.** Run `cd android && ./gradlew assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Commit:** `git commit -m "feat(segments): keep automatic rewinds out of skip segments"`.

---

### Task 5: Previews in the manager

**Files:**
- Modify: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentSkipManager.kt`

**Interfaces:**
- Produces:
  - `fun previewSegment(id: String)`:
    - Remember `restoreMs = getCurrentTime()`.
    - Suppress segment `id`, internal-seek to its `startMs`, and start playing.
    - Its end message (or a dedicated stop message at `endMs`) pauses, internal-seeks to `restoreMs`, clears suppression, and emits `onPreviewEnded`.
  - `fun previewTransition(id: String)`:
    - Remember `restoreMs`, internal-seek to `max(0, startMs - 5000)`, and play.
    - The normal start message triggers `performSkip`. When a transition preview is active, `performSkip` does not end the episode for an outro. Instead it pauses, restores, and emits `onPreviewEnded`.
    - Otherwise, after the skip it schedules a stop message at `landing + 5000` that pauses, restores, and emits `onPreviewEnded`.
  - `fun stopPreview()`: pauses, restores, and emits `onPreviewEnded`.
  - A manual seek during a preview (via `onSeek`) or the user pausing ends the preview **without** restoring, and emits `onPreviewEnded`.

Use the service's existing play/pause methods (check their names in `PlayerNotificationService`). Do not call `currentPlayer.pause()` directly, because the service methods keep progress sync and the notification consistent.

- [ ] **Step 1: Implement the preview functions.**
- [ ] **Step 2: Build.** `cd android && ./gradlew assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Commit:** `git commit -m "feat(segments): add segment and transition previews"`.

---

### Task 6: AbsSegments Capacitor plugin

**Files:**
- Create: `android/app/src/main/java/com/audiobookshelf/app/plugins/AbsSegments.kt`
- Modify: `android/app/src/main/java/com/audiobookshelf/app/MainActivity.kt` (:47-51, `registerPlugin(AbsSegments::class.java)  // segment-skip`)
- Create: `plugins/capacitor/AbsSegments.js` (`registerPlugin('AbsSegments', { web: () => new AbsSegmentsWeb() })`; the web class returns `{ segments: [] }` / resolves no-ops; `export { AbsSegments }`; no Nuxt registration needed because components import it directly)

**Interfaces:**
- Consumes: `SegmentSkipManager` via `(activity as MainActivity).foregroundService.segmentSkipManager` (guard with `isPlayerNotificationServiceInitialized()`; reject the call with `"Player not ready"` if not).
- Produces (all run on the main thread via `Handler(Looper.getMainLooper()).post`; all operate on the **current** session):

| Method | Args | Resolves |
|---|---|---|
| `getSegments` | – | `{ segments: SkipSegment[], available: boolean }`. `available` is false when not a podcast episode, key is null, or cast. |
| `getCurrentTimeMs` | – | `{ value: number }` |
| `addSegment` | `{ startMs, endMs }` | `{ segment }` or reject `"invalid"` |
| `updateSegment` | `{ id, startMs, endMs }` | `{ segment }` or reject `"invalid"` |
| `deleteSegment` | `{ id }` | `{}` |
| `previewSegment` / `previewTransition` | `{ id }` | `{}` |
| `stopPreview`, `skipCurrentSegment`, `undoLastSkip` | – | `{}` |

  - Events via `notifyListeners`: `onSegmentSkipped {segmentId, fromMs, toMs}`, `onInsideSegment {segmentId|null}`, `onSegmentsChanged {segments}`, `onPreviewEnded {}`. These are set in `load()` through `SegmentEvents.listener`. Serialize with the project's existing `jacksonMapper` pattern, as `AbsAudioPlayer` does.

- [ ] **Step 1: Implement the Kotlin plugin and register it.**
- [ ] **Step 2: Implement the JS wrapper.**
- [ ] **Step 3: Build.** `cd android && ./gradlew assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 4: Commit:** `git commit -m "feat(segments): expose segments via AbsSegments plugin"`.

---

### Task 7: Strings

**Files:**
- Modify: `strings/en-us.json`, `strings/de.json` (insert in sorted order; keep all other lines untouched)

| Key | en-us | de |
|---|---|---|
| `ButtonPreviewSegment` | Segment | Segment |
| `ButtonPreviewTransition` | Transition | Übergang |
| `ButtonSkipSegment` | Skip | Überspringen |
| `ButtonUndoSkip` | Undo | Rückgängig |
| `HeaderSkipSegments` | Skip segments | Übersprungene Segmente |
| `LabelInsideSkipSegment` | In a skipped segment | In einem übersprungenen Segment |
| `LabelSegmentEnd` | End | Ende |
| `LabelSegmentMarking` | Marking segment… | Segment wird markiert… |
| `LabelSegmentStart` | Start | Start |
| `MessageNoSkipSegments` | No segments yet. Tap the scissors while listening to mark one. | Noch keine Segmente. Tippe beim Hören auf die Schere, um eines zu markieren. |
| `ToastSegmentInvalid` | Segment end must be after its start | Das Segmentende muss nach dem Start liegen |
| `ToastSegmentSkipped` | Segment skipped | Segment übersprungen |

- [ ] **Step 1: Insert the keys.**
- [ ] **Step 2: Verify sorting and JSON validity:** `python3 -c "import json;[(lambda d:(print(f, list(d)==sorted(d))))(json.load(open(f))) for f in ['strings/en-us.json','strings/de.json']]"`. Expected: both `True`.
- [ ] **Step 3: Commit:** `git commit -m "feat(segments): add segment skip strings"`.

---

### Task 8: Vue UI (mark button, notice, segments modal)

**Files:**
- Create: `components/segments/SegmentControls.vue`
- Create: `components/segments/SegmentNotice.vue`
- Create: `components/modals/SegmentsModal.vue`
- Modify: `components/app/AudioPlayer.vue`. In the fullscreen top controls bar (:65-80), add `<segments-segment-controls v-if="isPodcast" @open="$emit('showSegments')" />  <!-- segment-skip -->`.
- Modify: `components/app/AudioPlayerContainer.vue`:
  - Add `@showSegments="showSegmentsModal = true"` on `<app-audio-player>`.
  - Add `<modals-segments-modal v-model="showSegmentsModal" />` and `<segments-segment-notice />` next to the bookmarks modal (:7).
  - Add the `showSegmentsModal: false` data field.
  - Mark every change `segment-skip`.

**Interfaces:**
- Consumes: `AbsSegments` (Task 6) and the strings (Task 7).
- Behavior:
  - **SegmentControls** has two icon buttons.
    - Scissors (`content_cut`):
      - 1st tap: `start = max(0, getCurrentTimeMs - 1000)` held in component state. The icon is highlighted, `LabelSegmentMarking` is shown, and a small × cancels.
      - 2nd tap: `addSegment({ startMs: start, endMs: now })`. On reject, `$toast.error(ToastSegmentInvalid)`.
    - List (`segment` icon) emits `open`.
    - Hidden when `getSegments().available` is false. Pending state resets when the session changes.
  - **SegmentNotice** is a small fixed banner above the player that listens to plugin events.
    - On `onSegmentSkipped`, it shows `ToastSegmentSkipped` with `ButtonUndoSkip` (→ `undoLastSkip`) for 5 s.
    - On `onInsideSegment` with an id, it shows `LabelInsideSkipSegment` with `ButtonSkipSegment` (→ `skipCurrentSegment`) until `onInsideSegment(null)`.
    - It removes its listeners on destroy, using the same pattern as `AudioPlayerContainer` mounted (:439-442).
  - **SegmentsModal** loads `getSegments` on open and refreshes on `onSegmentsChanged`. Each row shows:
    - start/end/duration formatted `h:mm:ss.t` (hours omitted when 0);
    - start and end steppers `−1s −0.1 +0.1 +1s`, each calling `updateSegment` immediately (if rejected, show the toast and keep the old values);
    - `▶ ButtonPreviewSegment`, `▶ ButtonPreviewTransition`, and delete.
    - While a preview runs, its button shows a stop icon (→ `stopPreview`) until `onPreviewEnded`.
    - Empty state: `MessageNoSkipSegments`.
    - Follow `BookmarksModal.vue` for modal structure and styling.

- [ ] **Step 1: Implement the three components and the hook lines.**
- [ ] **Step 2: Build the web assets and sync.** Run: `npm run generate && npx cap sync android && cd android && ./gradlew assembleDebug`. Expected: both builds succeed and there are no Vue compile errors.
- [ ] **Step 3: Commit:** `git commit -m "feat(segments): add segment marking, notice and editor UI"`.

---

### Task 9: On-device verification and measurement

No new files unless a fix is needed. Install the debug APK on a device with a podcast episode (streamed and downloaded) and go through the checklist. Watch `adb logcat -s SegmentSkip`.

- [ ] **Step 1: Functional checklist** (each item passes or gets fixed in the owning task's files, followed by a fix commit):
  1. Mark a segment live. Start is 1 s before the first tap and the segment appears in the modal.
  2. Normal playback skips it, the notice shows "Segment skipped", and Undo returns to the start and plays it through.
  3. Screen off, and also starting from the notification: the skip still happens.
  4. Seek into the middle of a segment: no skip, the "Skip" button appears, and it works.
  5. Pause just after a segment end (within the auto-rewind window) and resume: playback continues at the segment end (Review Focus 1).
  6. Close the app with the position inside a segment and reopen/resume: no auto skip, the "Skip" button is shown (Review Focus 2).
  7. Two touching segments are skipped in one jump. A segment reaching the episode end finishes the episode normally (Review Focus 3).
  8. Nudge a segment while inside it: no jump, and the notice switches to "Skip" (Review Focus 4).
  9. The segment and transition previews play as specified and return to the old position. The transition preview sounds the same as real playback.
  10. Segments on the streamed and the downloaded copy of the same episode are shared.
  11. Audiobooks show no segment UI. A cast session (if available) does not crash.
  12. (Added after the final review.) Transition preview: no Undo banner remains after the restore. Segment preview of a segment followed by a touching one: no spurious skip.
  13. Nudge start/end while a segment or transition preview is playing: the preview ends and restores cleanly.
  14. Undo, then the "Skip" button appears. A preview that restores to a position inside a segment shows "Skip".
  15. Resume inside a segment from the notification or Android Auto, then open the app: "Skip" is shown. The same after rotating the device or the Activity being recreated.
  16. Undo of a chain of two touching segments plays both.
  17. Outro skip: the episode is marked finished, progress syncs, and the next queued episode starts.
  18. A download made before this feature shares segments with the stream. An HLS (transcoded) stream also skips.
  19. Pausing via headset or a phone call during a preview ends it, and "Skip" is shown if inside a segment.
  20. The banner position works with the mini player, the fullscreen player, and the open modal.
- [ ] **Step 2: Measure.** From the logs, record:
  - the delivery latency (actual minus scheduled ms) at 1.0× and 1.5×;
  - the landing deviation after the seek, on at least one VBR MP3 episode.
  If the start latency is audible, add a lead constant in `SegmentLogic` (with a test) that is used by scheduling for both preview and playback. If the landing deviation is audible, enable more exact seeking with a minimal change and note the load-time impact.
- [ ] **Step 3: Record the results** in a short "Measurements" section appended to the spec, and commit it: `git commit -m "docs(segments): record skip timing measurements"`.

---

## Amendment 1 tasks: accurate-seeking gating (spec "Amendment 1")

Global constraints above still apply. Extra constraints:
- The segment feature is active only for **accurate** playback (spec rule 1–3), decided in `preparePlayer`.
- New device setting `enableMp3IndexSeekingOffline`, default `false`. If the global `enableMp3IndexSeeking` is on, the UI shows the new toggle as on and disabled, and its own stored value is kept.
- If the feature is inactive, nothing is scheduled or skipped and no notice events are emitted. Scissors and list buttons are greyed out, and tapping them shows the toast `ToastSegmentsNeedAccurateSeeking`.

### Task 10: Accurate-seeking rule, setting field, player wiring

**Files:**
- Modify: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentLogic.kt` and its test `SegmentLogicTest.kt`
- Modify: `android/app/src/main/java/com/audiobookshelf/app/data/DeviceClasses.kt`. `DeviceSettings` (~:157) gets `var enableMp3IndexSeekingOffline: Boolean = false`, plus the default in `default()` (~:186). Check that Jackson/Paper still load previously stored settings that lack the field (Kotlin default value or `@JsonIgnoreProperties`/default handling as the class already does for other fields).
- Modify: `android/app/src/main/java/com/audiobookshelf/app/player/PlayerNotificationService.kt`. Both extractor branches (~:506 local, ~:522 stream) use `SegmentLogic.indexSeekingEnabled(...)` instead of reading only the global flag, marked `// segment-skip`.
- Modify: `android/app/src/main/java/com/audiobookshelf/app/segments/SegmentSkipManager.kt`. Add `accurate` state, computed in `onSessionPrepared` from the session and the settings. The manager is active only if `currentPlayer === mPlayer && accurate`. Add `fun isAccurate(): Boolean`.
- Modify: `android/app/src/main/java/com/audiobookshelf/app/plugins/AbsSegments.kt` and `plugins/capacitor/AbsSegments.js` (web stub: `accurate: false`). `getSegments` additionally resolves `accurate: boolean`. `available` keeps its meaning (podcast episode, key, ExoPlayer).

**Interfaces (SegmentLogic, pure):**
- `fun isMp3Track(mimeType: String?, pathOrUrl: String?): Boolean`. True for `audio/mpeg`, `audio/mp3`, `audio/mpeg3` or `audio/x-mpeg` (case-insensitive), or a path/URL ending in `.mp3` (ignoring any query string).
- `fun indexSeekingEnabled(globalEnabled: Boolean, offlineEnabled: Boolean, isLocal: Boolean): Boolean` = `globalEnabled || (isLocal && offlineEnabled)`.
- `fun isAccurateSeeking(isHls: Boolean, tracks: List<Pair<String?, String?>>, indexSeeking: Boolean): Boolean` = `isHls || tracks.none { isMp3Track(it.first, it.second) } || indexSeeking`. Each pair is (mimeType, path/URL) of one audio track; use whatever path or URL field `AudioTrack` has (contentUrl / localFileId path).

- [ ] **Step 1: Write failing tests.**
  - `isMp3Track`: `audio/mpeg` → true; `AUDIO/MPEG` → true; `audio/mp4` → false; `null` mime with `x/ep.mp3?token=1` → true; `audio/aac` with `.m4a` → false.
  - `indexSeekingEnabled`: (true, false, false) → true; (false, true, true) → true; (false, true, false) → false; (false, false, true) → false.
  - `isAccurateSeeking`: HLS with MP3 and no index seeking → true; one m4a track → true; MP3 without index seeking → false; MP3 with index seeking → true; mixed MP3 + m4a without index seeking → false.
- [ ] **Step 2: Run them and confirm they fail.** `nix develop -c bash -c 'cd android && ./gradlew testDebugUnitTest --tests "*SegmentLogicTest*"'`
- [ ] **Step 3: Implement the logic, the setting field, the extractor wiring, the manager gating and the plugin field.**
- [ ] **Step 4: Run tests and build.** `nix develop -c bash -c 'cd android && ./gradlew testDebugUnitTest assembleDebug'`. Expected: all pass, BUILD SUCCESSFUL.
- [ ] **Step 5: Commit:** `feat(segments): require accurate seeking, add offline index seeking`

### Task 11: Settings toggle and strings

**Files:**
- Modify: `pages/settings.vue`.
  - Below the existing MP3 index-seeking row (~:56-62), add a row with `ui-toggle-switch` bound to `settings.enableMp3IndexSeekingOffline`.
  - Its displayed value is `settings.enableMp3IndexSeeking || settings.enableMp3IndexSeekingOffline`. It is disabled (not toggleable, visually muted) while `settings.enableMp3IndexSeeking` is true.
  - Add an info icon that uses a new `settingInfo` entry, following the `enableMp3IndexSeeking` pattern (~:255, ~:566).
  - Add the default `enableMp3IndexSeekingOffline: false` in data (~:208) and in any settings init/merge code.
  - Mark each change `segment-skip`.
- Modify: `strings/en-us.json`, `strings/de.json` (sorted, case-sensitive ASCII):

| Key | en-us | de |
|---|---|---|
| `LabelEnableMp3IndexSeekingOffline` | Enable mp3 index seeking for offline playback | MP3-Index-Seeking bei Offline-Wiedergabe aktivieren |
| `LabelEnableMp3IndexSeekingOfflineHelp` | Uses index seeking only for downloaded episodes, so seeking in local MP3 files is exact while streaming stays fast. Required for skip segments in MP3 episodes. Takes effect the next time playback is started. | Nutzt Index-Seeking nur für heruntergeladene Episoden: Springen in lokalen MP3-Dateien ist exakt, Streaming bleibt schnell. Für Segmente in MP3-Episoden erforderlich. Wirkt ab dem nächsten Start der Wiedergabe. |
| `ToastSegmentsNeedAccurateSeeking` | Skip segments need accurate seeking. Enable mp3 index seeking (for offline playback) in settings, then restart playback. | Segmente benötigen genaues Springen. Aktiviere MP3-Index-Seeking (bei Offline-Wiedergabe) in den Einstellungen und starte die Wiedergabe neu. |

- [ ] **Step 1: Implement and check sorting/JSON validity** (same Python check as Task 7).
- [ ] **Step 2: Build:** `nix develop -c bash -c 'npm run generate && npx cap sync android && cd android && ./gradlew assembleDebug'`
- [ ] **Step 3: Commit:** `feat(segments): add offline mp3 index seeking setting`

### Task 12: Grey out segment UI when not accurate

**Files:**
- Modify: `components/segments/SegmentControls.vue`.
  - Render when `available` (as now). Read `accurate` from `getSegments` on mount and on session change.
  - If `!accurate`: both icons use a muted, disabled look. A tap shows `$toast.info(ToastSegmentsNeedAccurateSeeking)` (or the closest existing toast level) and does nothing else. Any pending mark is cleared.
- `SegmentNotice.vue` and `SegmentsModal.vue` need no gating, because native emits nothing when inactive. Verify the modal cannot be opened while `!accurate`.

- [ ] **Step 1: Implement.**
- [ ] **Step 2: Build** (same command as Task 11). Commit: `feat(segments): grey out segment controls without accurate seeking`

### Task 13: On-device check of the gating (append to Task 9)

- [ ] Streamed MP3 episode with both settings off: the icons are greyed and the toast appears. Existing segments are **not** skipped and no notice is shown.
- [ ] Downloaded MP3 episode with only the offline setting on (after restarting playback): the feature works. Seeking is exact, and the same preview sounds identical on repeated attempts.
- [ ] Streamed episode with the offline setting on: still greyed, and streaming seeks stay fast.
- [ ] Global setting on: the offline toggle shows on and is disabled. Turning the global setting off restores the offline toggle's own value.
- [ ] A non-MP3 (M4A) episode, if available: the feature is active with both settings off.
- [ ] Downloaded MP3 episode with the offline setting **off**: greyed (local MP3 detection relies on the track `mimeType`, because local paths are `content://` URIs).
- [ ] Segments modal open while switching to an episode without accurate seeking: no previews or edits take effect (the modal may stay open; acceptable).
- [ ] Then continue the remaining Task 9 checklist (items 1–20 and the measurements), on a downloaded episode with accurate seeking.
