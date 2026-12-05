# Local Segment Skipping for Podcasts (Android)

Status: Draft · Date: 2026-12-05

## Intent and Why

The listener plays podcast episodes in the audiobookshelf Android app **multiple times**. Many episodes contain sponsored sections. On the first listen, the user wants to conveniently mark these sections so they are skipped automatically on every later listen. The model is SponsorBlock, but **purely local**: there is no remote server, and the audiobookshelf server learns nothing about it.

At first, the user will edit many episodes they already know well and in which they expect the ads. Marking therefore has to be fast. Fine-tuning has to be precise and easy to control.

## Goals

- Mark segments per podcast episode **live while listening** (start/end via a button).
- **Fine-tune** segments in a per-episode list (100 ms steps plus coarser steps), **preview** them, and **delete** them.
- Skip automatically during playback, including with the screen off, via the notification, and via Android Auto.
- **The cut during real playback must sound exactly like the preview.** Exact millisecond accuracy, on the other hand, is not important.
- The fork should stay easy to merge with upstream `advplyr/audiobookshelf-app`.

## Non-goals

- No upload, sharing, or synchronization with the server or other devices.
- No iOS, no web.
- No Chromecast polish. At most it must not break (see below).
- No audiobooks. The UI appears only for podcast episodes.
- No export/import and no global on/off setting (see *Design calls*). Export/import is out of scope for this milestone but is an important planned follow-up: until it exists, segments are lost on reinstall or data wipe.
- No segment categories (sponsor/intro/...), only "segment".

## Anti-goals (a failure even if it "works")

- The preview sounds different from the later skip, e.g. because it uses a different seek path.
- Skipping works only while the app UI is open.
- Broad refactors of existing upstream files that turn every merge into conflict work.
- Segments alter the episode's duration, chapter times, or the time base of the progress reported to the server (i.e. no rewriting of the media timeline). Note that the reported progress naturally changes when a segment is skipped, because the playhead really moves. That is intended.

## Constraints from the code

- Playback runs in the native foreground service `PlayerNotificationService.kt` (ExoPlayer, via `currentPlayer`). Position helpers are `getCurrentTime()` (ms across all tracks) and `seekPlayer(timeMs)`.
- There is no native polling loop with sufficient frequency: `MediaProgressSyncer` ticks every 15 s, `SleepTimerManager` every 1 s.
- The WebView is throttled or paused in the background. Skipping therefore has to run natively.
- Vue ↔ native: the `AbsAudioPlayer` plugin is implemented in `plugins/capacitor/AbsAudioPlayer.js` and `NA/plugins/AbsAudioPlayer.kt`. The Vue UI reads the position by polling.
- Episode identity: `PlaybackSession` has `libraryItemId`/`episodeId` (server) as well as `localLibraryItemId`/`localEpisodeId`. Local episodes carry `serverEpisodeId`, and `LocalLibraryItem.libraryItemId` points to the server item.
- Native storage via Paper DB (`DbManager.kt`).

## Approaches

1. **Native core + Vue UI (chosen).** Storage and skipping run natively. Skipping is triggered by an ExoPlayer `PlayerMessage` exactly at the segment start position. The preview uses the same mechanism. The Vue UI talks to the native part through a **new, separate** Capacitor plugin. *Pros:* works in the background and with Android Auto, preview and playback behave identically, and there are few changes to upstream files. *Cons:* more Kotlin.
2. **Storage in Vue, handed to the player at session start.** If playback starts without a running WebView (Android Auto, notification, Bluetooth button), the player lacks the segments. Rejected.
3. **Cut segments out of the media source** (clipping/concatenating MediaSource). The cuts would be seamless, but duration, progress reporting, and chapter times would be distorted. This is a deep change to the player with high merge risk. Rejected.

Chosen: approach 1.

## Design

### Data model

```
SkipSegment { id: String (UUID), startMs: Long, endMs: Long, createdAt: Long }
```

- Times are milliseconds from the start of the episode, i.e. the same time base as `getCurrentTime()`/`seekPlayer()`.
- Invariant: `0 ≤ startMs < endMs`. `endMs` may extend up to the episode duration.
- Segments are stored **per episode** under a **canonical key**:
  - If server IDs are known (streaming, or a local download with `libraryItemId` + `serverEpisodeId`): `server:<libraryItemId>:<episodeId>`.
  - Otherwise (purely local, never matched item): `local:<localLibraryItemId>:<localEpisodeId>`.
  - This way streaming and download of the same episode share their segments. If the server changes, the associations are lost. That is accepted.
- Stored in a **new Paper book** (e.g. `skipSegments`), key → list of segments. The class goes into its own new file. `DeviceData` and existing books stay untouched.

### Skipping during playback (native)

A new class (working title `SegmentSkipManager`, in the new package `com.audiobookshelf.app.segments`) is created in `PlayerNotificationService` next to the `sleepTimerManager`.

- **Load:** When a `PlaybackSession` starts, it loads the segments for the canonical key.
- **Schedule:** For each segment it schedules an ExoPlayer `PlayerMessage` at `startMs`. For episodes with multiple tracks, the position is converted to window index + offset, analogous to `seekPlayer`. The message is delivered on the main looper.
- **Reschedule:** after a session change, after segments are modified, and as needed on position jumps.
- **Trigger:** When playback reaches `startMs` (i.e. enters the segment "from the front"), it seeks to the segment end via `seekPlayer`. If segments overlap or touch, it jumps to the end of the whole chain. Afterwards the `onSegmentSkipped` event is sent to the UI.
- **Manually jumped into:** If the user jumps into the middle of a segment (seek, chapter jump, resuming a session inside a segment), it does **not** skip automatically. Instead the `onInsideSegment` event is sent to the UI. When the segment is left, another event follows that resets the state.
- **Undo:** Jumps back to the segment start. The affected segment is then suppressed until playback has left it.
- **Segment up to the end of the episode** (outro ad): The jump ends the episode normally, using the regular completion and sync path as for a natural end. `seekPlayer` clamps targets to `duration − 2 s`, so this case needs its own completion path. The "transition" preview uses the same path for such segments but does not end the episode, it only pauses.
- **Automatic backward jumps** (rewind on resume after a pause, sleep timer rewind, etc.) do not count as manually jumping in. If they land in a segment, the position is set to the segment end.
- **Manual jumps** all count the same: jump forward/back, progress bar, notification, Android Auto, chapter jump. If the target is inside a segment, it is not skipped and `onInsideSegment` is sent instead. The chain logic applies only to automatic skipping of touching or overlapping segments. A later, non-touching segment triggers normally once playback reaches it.
- **Editing during playback:** Every change resets the suppression and undo state and reschedules. No active jump happens, even if the playhead ends up inside a segment afterwards. Then "manually inside" applies and the "Skip" button appears.
- **Chromecast** (no `ExoPlayer`, hence no `PlayerMessage`): no effort. Skipping is simply inactive there, or a trivial fallback if it costs almost nothing (decided during the build).
- **Upstream touchpoints:** only hook-in lines in `PlayerNotificationService.kt` (creation, session start, possibly a seek hook) and `PlayerListener.kt`.

### Seek accuracy

Many podcasts are VBR MP3s. `PlayerNotificationService` already enables `setConstantBitrateSeekingEnabled(true)`. For VBR MP3 without an index, seeking can still be inaccurate. For other formats, `SeekParameters` (exact vs. closest sync point) is more relevant. What matters is that **preview and real skipping use exactly the same seek path**. That way they sound the same even if the target position deviates slightly.

Approach: measure first, then improve if needed. The builder checks on real episodes how large the deviation is. If it is noticeable, the builder can enable more accurate seeking (e.g. MP3 index seeking, `SeekParameters.EXACT`). This affects the whole player, so it should be done as a small, clearly delimited change, documenting the impact on load time and memory.

The delivery latency of `PlayerMessage` (also at playback speed ≠ 1.0) is measured as well. If a few tens of milliseconds of the segment are audible, a small lead time is introduced. It applies **equally to preview and real playback**.

### Live marking (Vue)

- New scissors button in the player, only for podcast episodes.
- **1st tap:** start = current position **− 1 s** (not below 0). The button now shows "End" with a running start marker.
- **2nd tap:** end = current position. The segment is saved and active immediately. If end ≤ start, it is discarded and a short message is shown.
- Between the taps the user can listen and seek normally.
- A started segment can be cancelled, e.g. with a long press or an ×.
- The "start set" state lives only in the UI. If the app is lost, the started segment is gone. That is accepted.

### Segment list (Vue modal)

The modal is opened from the player, analogous to bookmarks and sleep timer in `AudioPlayerContainer.vue`.

Each segment has:
- Display of start, end, and duration with tenths of a second.
- Shift start and end: **±0.1 s** and **±1 s**.
- **▶ Segment:** plays only the segment itself, without skipping, and pauses at the end.
- **▶ Transition:** plays from `start − 5 s`, jumps to the segment end via the **same native mechanism**, and pauses at `end + 5 s`.
- **Delete.**

The modal opens only from the player and always refers to the **currently loaded** episode. Previews run on the live player. Changes are saved and rescheduled immediately. After a preview, the player is back at the position from before the preview and paused.

### Hints in the player

- After an automatic skip: a short "Segment skipped" hint with **Undo** (visible for a few seconds).
- While manually inside a segment: a **"Skip"** button. It jumps to the segment end, via the same path.
- The hints exist only in the app UI. There are no hints in the notification and Android Auto; skipping itself still happens there.

### New Capacitor plugin

A separate plugin (working title `AbsSegments`, JS wrapper under `plugins/capacitor/`, registered with one line in `MainActivity`). Methods, roughly:
- `getSegments(session/episode)`, `saveSegment`, `updateSegment`, `deleteSegment`
- `previewSegment(id)`, `previewTransition(id)`, `skipCurrentSegment()`, `undoLastSkip()`

Events: `onSegmentSkipped`, `onInsideSegment` (including leaving), possibly `onSegmentsChanged`. The builder decides the exact shape.

### Strings

New UI strings go in as new keys in `strings/en-us.json` (English is the base). A German translation in `strings/de.json` is welcome as an addition. The builder may keep them bundled or in a separate structure if that noticeably reduces merge conflicts. Repo content (code, comments, docs) is English.

## Design calls (made during design, for review)

- **No global on/off setting.** Undo and the "Skip" button cover the use cases. A settings switch would touch additional upstream files.
- **No export/import in this milestone.** Segments are lost on reinstall or data wipe. This is an important planned follow-up and should be added soon.
- **Preview margin of 5 s** before and after the segment, fixed.
- **After the preview**, return to the old position, paused.
- **Coarse step of 1 s** in addition to 0.1 s.
- **Outro segment** ends the episode normally (it then counts as fully listened, and the queue continues).
- **Automatic backward jumps** into a segment land at the segment end.
- **Editing** never triggers a jump.
- **Lead time against latency** only if measurably needed, and then identical for preview and playback.

## Left to the builder

- Exact plugin API, class and file names, event payloads.
- How position jumps are detected (seek hook in `seekPlayer` vs. `onPositionDiscontinuity`).
- Whether and how MP3 seek accuracy is improved (after measurement, see above).
- Exact placement and design of button, hint, and modal in the existing player layout.
- Test strategy: unit tests for pure logic (key building, segment chains, finding the segment at position x) where the project allows it; the rest as manual testing on the device.
