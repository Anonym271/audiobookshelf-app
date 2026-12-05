package com.audiobookshelf.app.segments

object SegmentLogic {
  const val MIN_SEGMENT_MS = 100L
  const val OUTRO_TOLERANCE_MS = 1000L

  fun segmentKey(
      libraryItemId: String?,
      episodeId: String?,
      localLibraryItemId: String?,
      localEpisodeId: String?
  ): String? {
    if (!libraryItemId.isNullOrBlank() && !episodeId.isNullOrBlank()) {
      return "server:$libraryItemId:$episodeId"
    }
    if (!localLibraryItemId.isNullOrBlank() && !localEpisodeId.isNullOrBlank()) {
      return "local:$localLibraryItemId:$localEpisodeId"
    }
    return null
  }

  fun normalize(startMs: Long, endMs: Long, durationMs: Long): Pair<Long, Long>? {
    val start = maxOf(startMs, 0L)
    val end = if (durationMs > 0) minOf(endMs, durationMs) else endMs
    if (end - start < MIN_SEGMENT_MS) return null
    return start to end
  }

  fun segmentAt(segments: List<SkipSegment>, posMs: Long): SkipSegment? =
      segments.filter { it.startMs <= posMs && posMs < it.endMs }.minByOrNull { it.startMs }

  /** Ids of all segments containing [posMs] (start inclusive, end exclusive). */
  fun idsAt(segments: List<SkipSegment>, posMs: Long): List<String> =
      segments.filter { it.startMs <= posMs && posMs < it.endMs }.map { it.id }

  fun chainEnd(segments: List<SkipSegment>, from: SkipSegment): Long {
    var end = from.endMs
    var extended = true
    while (extended) {
      extended = false
      for (s in segments) {
        if (s.startMs <= end && s.endMs > end) {
          end = s.endMs
          extended = true
        }
      }
    }
    return end
  }

  fun isOutro(endMs: Long, durationMs: Long): Boolean =
      durationMs > 0 && endMs >= durationMs - OUTRO_TOLERANCE_MS

  fun toTrackPosition(globalMs: Long, trackStartOffsetsMs: List<Long>): Pair<Int, Long> {
    if (trackStartOffsetsMs.isEmpty()) return 0 to globalMs
    val idx = trackStartOffsetsMs.indexOfLast { it <= globalMs }.coerceAtLeast(0)
    return idx to (globalMs - trackStartOffsetsMs[idx])
  }

  private val MP3_MIME_TYPES = setOf("audio/mpeg", "audio/mp3", "audio/mpeg3", "audio/x-mpeg")

  fun isMp3Track(mimeType: String?, pathOrUrl: String?): Boolean {
    if (mimeType != null && mimeType.trim().lowercase() in MP3_MIME_TYPES) return true
    val path = pathOrUrl?.substringBefore('?')?.substringBefore('#') ?: return false
    return path.endsWith(".mp3", ignoreCase = true)
  }

  fun indexSeekingEnabled(globalEnabled: Boolean, offlineEnabled: Boolean, isLocal: Boolean): Boolean =
      globalEnabled || (isLocal && offlineEnabled)

  /** Each track pair is (mimeType, path or URL). */
  fun isAccurateSeeking(
      isHls: Boolean,
      tracks: List<Pair<String?, String?>>,
      indexSeeking: Boolean
  ): Boolean = isHls || tracks.none { isMp3Track(it.first, it.second) } || indexSeeking
}
