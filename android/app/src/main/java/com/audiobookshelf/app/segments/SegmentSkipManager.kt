package com.audiobookshelf.app.segments

import android.os.Looper
import android.util.Log
import com.audiobookshelf.app.player.PlayerNotificationService
import com.google.android.exoplayer2.PlayerMessage
import java.util.UUID

/** Skips locally stored segments during playback using ExoPlayer position messages. */
class SegmentSkipManager(private val service: PlayerNotificationService) {
  private val tag = "SegmentSkip"

  private data class Marker(val segmentId: String, val isStart: Boolean)

  private var key: String? = null
  private var segments: List<SkipSegment> = emptyList()
  private val messages = mutableListOf<PlayerMessage>()
  private val suppressed = mutableSetOf<String>()
  private var lastSkipped: SkipSegment? = null

  // Seeks issued by this manager whose SEEK discontinuity has not been reported to onSeek yet
  private var pendingInternalSeeks = 0
  private var expectedLandingMs: Long? = null

  private val isActive: Boolean
    get() = service.currentPlayer === service.mPlayer

  fun onSessionPrepared() {
    if (!isActive) return
    cancelMessages()
    suppressed.clear()
    lastSkipped = null
    pendingInternalSeeks = 0
    val session = service.currentPlaybackSession
    key =
        if (session != null && session.isPodcastEpisode) {
          SegmentLogic.segmentKey(
              session.libraryItemId,
              session.episodeId,
              session.localLibraryItemId,
              session.localEpisodeId)
        } else null
    segments = key?.let { SegmentStore.get(it) } ?: emptyList()
    schedule()
    emitInside()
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
    // Manual seek: forget undo suppression
    suppressed.clear()
    emitInside()
  }

  fun segments(): List<SkipSegment> = segments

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
    suppressed.add(segment.id)
    lastSkipped = null
    internalSeek(segment.startMs)
    return true
  }

  fun clear() {
    cancelMessages()
    segments = emptyList()
    key = null
    suppressed.clear()
    lastSkipped = null
    pendingInternalSeeks = 0
  }

  private fun changed(k: String, newSegments: List<SkipSegment>): Boolean {
    val sorted = newSegments.sortedBy { it.startMs }
    try {
      SegmentStore.put(k, sorted)
    } catch (e: Exception) {
      Log.e(tag, "Failed to persist segments for $k; keeping previous state", e)
      return false
    }
    segments = sorted
    suppressed.clear()
    schedule()
    SegmentEvents.listener?.onSegmentsChanged(segments)
    emitInside()
    return true
  }

  private fun emitInside() {
    val inside = SegmentLogic.segmentAt(segments, service.getCurrentTime())
    SegmentEvents.listener?.onInsideSegment(inside?.id)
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
            .createMessage { _, payload -> handle(payload as Marker, ms) }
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

  private fun handle(marker: Marker, scheduledMs: Long) {
    if (!isActive) return
    Log.d(tag, "message ${if (marker.isStart) "start" else "end"} scheduled=$scheduledMs actual=${service.getCurrentTime()}")
    if (marker.isStart) {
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
    lastSkipped = segment
    if (SegmentLogic.isOutro(to, duration)) {
      val lastIndex = service.mPlayer.mediaItemCount - 1
      val lastDurationMs =
          service.currentPlaybackSession?.audioTracks?.lastOrNull()?.durationMs ?: 0L
      pendingInternalSeeks++
      service.mPlayer.seekTo(lastIndex, lastDurationMs)
    } else {
      internalSeek(to)
    }
    expectedLandingMs = to
    Log.d(tag, "skipped segment=${segment.id} from=$from to=$to")
    SegmentEvents.listener?.onSegmentSkipped(segment.id, from, to)
    // The end message may not be delivered when landing exactly on the end
    SegmentEvents.listener?.onInsideSegment(SegmentLogic.segmentAt(segments, to)?.id)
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
    pendingInternalSeeks++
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
