package com.audiobookshelf.app.segments

import android.os.Looper
import android.util.Log
import com.audiobookshelf.app.player.PlayerNotificationService
import com.google.android.exoplayer2.PlayerMessage
import java.util.UUID

/** Skips locally stored segments during playback using ExoPlayer position messages. */
class SegmentSkipManager(private val service: PlayerNotificationService) {
  private val tag = "SegmentSkip"
  private val PREVIEW_CONTEXT_MS = 5000L
  private val STOP_END_MARGIN_MS = 250L

  private data class Marker(val segmentId: String, val isStart: Boolean)

  private object StopMarker

  private var key: String? = null
  private var segments: List<SkipSegment> = emptyList()
  private val messages = mutableListOf<PlayerMessage>()
  private val suppressed = mutableSetOf<String>()
  private var lastSkipped: SkipSegment? = null

  // Seeks issued by this manager whose SEEK discontinuity has not been reported to onSeek yet
  private var pendingInternalSeeks = 0
  private var expectedLandingMs: Long? = null

  // Preview state: restoreMs != null while a preview is active
  private var previewRestoreMs: Long? = null
  private var previewSegmentId: String? = null
  private var previewIsTransition = false
  private var previewStopMessage: PlayerMessage? = null

  private var accurate = false

  private val isActive: Boolean
    get() = service.currentPlayer === service.mPlayer && accurate

  /** Whether index seeking applies to [session]; shared with the extractor setup so they agree. */
  fun indexSeekingFor(session: com.audiobookshelf.app.data.PlaybackSession): Boolean {
    val settings = com.audiobookshelf.app.device.DeviceManager.deviceData.deviceSettings
    return SegmentLogic.indexSeekingEnabled(
        settings?.enableMp3IndexSeeking == true,
        settings?.enableMp3IndexSeekingOffline == true,
        session.isLocal)
  }

  fun isAccurate(): Boolean = accurate

  fun onSessionPrepared() {
    if (service.currentPlayer !== service.mPlayer) {
      // Drop the previous session's state so stale segments are not reported
      clear()
      return
    }
    accurate = false
    cancelMessages()
    resetPreview(notify = true)
    suppressed.clear()
    lastSkipped = null
    pendingInternalSeeks = 0
    expectedLandingMs = null
    val session = service.currentPlaybackSession
    accurate =
        session != null &&
            SegmentLogic.isAccurateSeeking(
                session.isHLS,
                session.audioTracks.map { it.mimeType to it.contentUrl },
                indexSeekingFor(session))
    key =
        if (session != null && session.isPodcastEpisode) {
          SegmentLogic.segmentKey(
              session.libraryItemId,
              session.episodeId,
              session.localLibraryItemId,
              session.localEpisodeId)
        } else null
    segments = key?.let { SegmentStore.get(it) } ?: emptyList()
    // Inactive (inaccurate) sessions keep the key and segments for display but never act
    schedule()
    if (accurate) emitInside()
  }

  fun onSeek() {
    if (!isActive) return
    schedule()
    if (pendingInternalSeeks > 0) {
      pendingInternalSeeks--
      expectedLandingMs?.let {
        Log.d(tag, "landing target=$it actual=${service.getCurrentTime()}")
        expectedLandingMs = null
      }
      return
    }
    // Manual seek: forget undo suppression and end any preview without restoring
    suppressed.clear()
    if (previewRestoreMs != null) endPreview(restore = false)
    emitInside()
  }

  fun segments(): List<SkipSegment> = segments

  /** Id of the segment containing the current position, or null. */
  fun insideSegmentId(): String? =
      if (isActive) SegmentLogic.segmentAt(segments, service.getCurrentTime())?.id else null

  /** True when the current session is a podcast episode played locally (not cast). */
  fun isAvailable(): Boolean = service.currentPlayer === service.mPlayer && key != null

  fun add(startMs: Long, endMs: Long): SkipSegment? {
    if (!isActive) return null
    val k = key ?: return null
    val (start, end) = SegmentLogic.normalize(startMs, endMs, service.getDuration()) ?: return null
    val segment = SkipSegment(UUID.randomUUID().toString(), start, end, System.currentTimeMillis())
    return if (changed(k, segments + segment)) segment else null
  }

  fun update(id: String, startMs: Long, endMs: Long): SkipSegment? {
    if (!isActive) return null
    val k = key ?: return null
    val existing = segments.find { it.id == id } ?: return null
    val (start, end) = SegmentLogic.normalize(startMs, endMs, service.getDuration()) ?: return null
    val updated = existing.copy(startMs = start, endMs = end)
    return if (changed(k, segments.map { if (it.id == id) updated else it })) updated else null
  }

  fun delete(id: String) {
    if (!isActive) return
    val k = key ?: return
    if (segments.none { it.id == id }) return
    changed(k, segments.filter { it.id != id })
  }

  fun skipCurrent(): Boolean {
    if (!isActive) return false
    val segment = SegmentLogic.segmentAt(segments, service.getCurrentTime()) ?: return false
    performSkip(segment)
    return true
  }

  fun undoLastSkip(): Boolean {
    if (!isActive) return false
    val segment = lastSkipped ?: return false
    // Suppress every segment of the skipped chain so the seek back does not skip again
    val chainEnd = SegmentLogic.chainEnd(segments, segment)
    suppressed.add(segment.id)
    segments.filter { it.startMs >= segment.startMs && it.startMs < chainEnd }.forEach {
      suppressed.add(it.id)
    }
    lastSkipped = null
    internalSeek(segment.startMs)
    emitInside()
    return true
  }

  fun clear() {
    accurate = false
    cancelMessages()
    resetPreview(notify = true)
    expectedLandingMs = null
    segments = emptyList()
    key = null
    suppressed.clear()
    lastSkipped = null
    pendingInternalSeeks = 0
  }

  /**
   * Reloads the segments from the store after a store-wide change (import, replace, delete-all).
   * Main thread only. Never seeks: segments around the current position are suppressed so the
   * playhead is not moved by segments that suddenly contain it.
   */
  fun reloadFromStore() { // segment-skip
    val k = key ?: return
    if (previewRestoreMs != null) endPreview(restore = true)
    segments = SegmentStore.get(k)
    lastSkipped = null
    suppressed.clear()
    suppressed.addAll(SegmentLogic.idsAt(segments, service.getCurrentTime()))
    schedule()
    SegmentEvents.listener?.onSegmentsChanged(segments)
    emitInside()
  }

  private fun changed(k: String, newSegments: List<SkipSegment>): Boolean {
    // Editing invalidates the preview's markers and stop position
    if (previewRestoreMs != null) endPreview(restore = true)
    val sorted = newSegments.sortedBy { it.startMs }
    try {
      SegmentStore.put(k, sorted)
    } catch (e: Exception) {
      Log.e(tag, "Failed to persist segments for $k; keeping previous state", e)
      return false
    }
    segments = sorted
    suppressed.clear()
    lastSkipped = null
    schedule()
    SegmentEvents.listener?.onSegmentsChanged(segments)
    emitInside()
    return true
  }

  private fun emitInside() {
    // insideSegmentId() is null for an inactive session, so no stale "inside" state is shown
    SegmentEvents.listener?.onInsideSegment(insideSegmentId())
  }

  private fun cancelMessages() {
    messages.forEach { it.cancel() }
    messages.clear()
  }

  private fun schedule() {
    cancelMessages()
    if (!isActive || segments.isEmpty()) return
    val offsets = trackOffsets()
    for (segment in segments) {
      send(segment.id, true, segment.startMs, offsets)
      send(segment.id, false, segment.endMs, offsets)
    }
  }

  private fun send(segmentId: String, isStart: Boolean, ms: Long, offsets: List<Long>) {
    val (window, offset) = SegmentLogic.toTrackPosition(ms, offsets)
    messages.add(
        service.mPlayer
            .createMessage { _, payload -> handle(payload ?: return@createMessage, ms) }
            .setLooper(Looper.getMainLooper())
            .setPosition(window, offset)
            .setPayload(Marker(segmentId, isStart))
            .setDeleteAfterDelivery(true)
            .send())
  }

  private fun trackOffsets(): List<Long> =
      if (service.mPlayer.mediaItemCount <= 1) emptyList()
      else
      service.currentPlaybackSession?.let { session ->
        List(session.audioTracks.size) { session.getTrackStartOffsetMs(it) }
      } ?: emptyList()

  private fun handle(marker: Any, scheduledMs: Long) {
    if (!isActive) return
    Log.d(tag, "message ${marker} scheduled=$scheduledMs actual=${service.getCurrentTime()}")
    if (marker is StopMarker) {
      endPreview(restore = true)
      return
    }
    marker as Marker
    if (marker.isStart) {
      // A segment preview plays through its own segment; neighbours must not interfere
      if (previewRestoreMs != null && !previewIsTransition) return
      if (marker.segmentId in suppressed) return
      val segment = segments.find { it.id == marker.segmentId } ?: return
      if (SegmentLogic.segmentAt(segments, service.getCurrentTime())?.id != segment.id) return
      performSkip(segment)
    } else {
      suppressed.remove(marker.segmentId)
      SegmentEvents.listener?.onInsideSegment(null)
    }
  }

  /** The single skip path, used for both automatic and manual skips. */
  private fun performSkip(segment: SkipSegment) {
    val from = service.getCurrentTime()
    val duration = service.getDuration()
    val to = SegmentLogic.chainEnd(segments, segment)
    val outro = SegmentLogic.isOutro(to, duration)
    if (outro && previewRestoreMs != null && previewIsTransition) {
      // Transition preview of an outro: do not end the episode
      endPreview(restore = true)
      return
    }
    val previewing = previewRestoreMs != null
    if (!previewing) lastSkipped = segment
    if (outro) {
      val lastIndex = service.mPlayer.mediaItemCount - 1
      // Prefer the player's own duration of the last item: the server-reported
      // duration can be shorter than what ExoPlayer considers the end (e.g. VBR
      // MP3 estimates), and seeking short of that end keeps playing the outro.
      val timeline = service.mPlayer.currentTimeline
      val playerDurationMs =
          if (lastIndex >= 0 && lastIndex < timeline.windowCount)
              timeline.getWindow(lastIndex, com.google.android.exoplayer2.Timeline.Window()).durationMs
          else com.google.android.exoplayer2.C.TIME_UNSET
      val lastDurationMs =
          if (playerDurationMs != com.google.android.exoplayer2.C.TIME_UNSET) playerDurationMs
          else service.currentPlaybackSession?.audioTracks?.lastOrNull()?.durationMs ?: 0L
      pendingInternalSeeks++
      service.mPlayer.seekTo(lastIndex, lastDurationMs)
    } else {
      internalSeek(to)
    }
    expectedLandingMs = to
    Log.d(tag, "skipped segment=${segment.id} from=$from to=$to")
    if (!previewing) SegmentEvents.listener?.onSegmentSkipped(segment.id, from, to)
    // The end message may not be delivered when landing exactly on the end
    SegmentEvents.listener?.onInsideSegment(SegmentLogic.segmentAt(segments, to)?.id)
    if (previewRestoreMs != null && previewIsTransition && previewStopMessage == null) {
      scheduleStop(to + PREVIEW_CONTEXT_MS, to)
    }
  }

  /** Plays the segment itself, then pauses and returns to the original position. */
  fun previewSegment(id: String) {
    if (!isActive) return
    val segment = segments.find { it.id == id } ?: return
    beginPreview(segment.id, transition = false)
    suppressed.add(id)
    internalSeek(segment.startMs)
    scheduleStop(segment.endMs, segment.startMs)
    startPlayingForPreview()
  }

  /** Plays the lead-in, the skip and the lead-out around a segment, then restores. */
  fun previewTransition(id: String) {
    if (!isActive) return
    val segment = segments.find { it.id == id } ?: return
    beginPreview(segment.id, transition = true)
    internalSeek(maxOf(0L, segment.startMs - PREVIEW_CONTEXT_MS))
    startPlayingForPreview()
  }

  private fun startPlayingForPreview() {
    // Deterministic: do not rely on the async SEEK discontinuity to reset the auto-rewind
    com.audiobookshelf.app.player.PlayerListener.lastPauseTime = 0
    service.play()
  }

  fun stopPreview() {
    if (!isActive || previewRestoreMs == null) return
    endPreview(restore = true)
  }

  /** Called when the player starts or stops playing; a pause ends a running preview. */
  fun onPlayingChanged(isPlaying: Boolean) {
    if (!isPlaying && previewRestoreMs != null) {
      endPreview(restore = false)
      emitInside()
    }
  }

  private fun beginPreview(segmentId: String, transition: Boolean) {
    // Keep the original restore position when switching between previews
    val restore = previewRestoreMs ?: service.getCurrentTime()
    previewStopMessage?.cancel()
    previewStopMessage = null
    previewSegmentId?.let { suppressed.remove(it) }
    previewRestoreMs = restore
    previewSegmentId = segmentId
    previewIsTransition = transition
  }

  private fun scheduleStop(requestedMs: Long, afterMs: Long) {
    // Messages at the very end of the media may not be delivered; stop safely before it,
    // but never at or before the position the preview started from
    val duration = service.getDuration()
    val ms =
        if (duration > 0) maxOf(afterMs + 1, minOf(requestedMs, duration - STOP_END_MARGIN_MS))
        else requestedMs
    val offsets = trackOffsets()
    val (window, offset) = SegmentLogic.toTrackPosition(ms, offsets)
    previewStopMessage =
        service.mPlayer
            .createMessage { _, payload -> handle(payload ?: return@createMessage, ms) }
            .setLooper(Looper.getMainLooper())
            .setPosition(window, offset)
            .setPayload(StopMarker)
            .setDeleteAfterDelivery(true)
            .send()
  }

  private fun resetPreview(notify: Boolean = false) {
    val wasActive = previewRestoreMs != null
    previewStopMessage?.cancel()
    previewStopMessage = null
    previewRestoreMs = null
    previewSegmentId = null
    previewIsTransition = false
    if (notify && wasActive) SegmentEvents.listener?.onPreviewEnded()
  }

  private fun endPreview(restore: Boolean) {
    val restoreMs = previewRestoreMs ?: return
    val segmentId = previewSegmentId
    // Clear state first so our own pause and seek are not treated as user actions
    resetPreview()
    segmentId?.let { suppressed.remove(it) }
    if (restore) {
      service.pause()
      internalSeek(restoreMs)
      emitInside()
    }
    SegmentEvents.listener?.onPreviewEnded()
  }

  /**
   * Runs a seek that is not user initiated (e.g. auto-rewind). Its SEEK discontinuity is swallowed,
   * and if it lands inside a segment the position moves to the end of that segment.
   */
  fun runAutomaticSeek(block: () -> Unit) {
    if (!isActive) {
      block()
      return
    }
    if (service.mPlayer.mediaItemCount > 0) pendingInternalSeeks++
    block()
    val inside = SegmentLogic.segmentAt(segments, service.getCurrentTime())
    if (inside != null) internalSeek(SegmentLogic.chainEnd(segments, inside))
    emitInside()
  }

  private fun internalSeek(ms: Long) {
    pendingInternalSeeks++
    service.seekPlayer(ms)
  }
}
