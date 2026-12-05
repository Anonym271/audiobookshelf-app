package com.audiobookshelf.app.segments

import android.util.Log
import io.paperdb.Paper

/** On-device persistence for skip segments, keyed by [SegmentLogic.segmentKey]. */
object SegmentStore {
  private const val TAG = "SegmentStore"
  private const val BOOK = "skipSegments"

  fun get(key: String): List<SkipSegment> {
    return try {
      val stored: ArrayList<SkipSegment>? = Paper.book(BOOK).read(key)
      stored?.sortedBy { it.startMs } ?: emptyList()
    } catch (e: Exception) {
      Log.e(TAG, "Failed to read segments for $key", e)
      emptyList()
    }
  }

  fun put(key: String, segments: List<SkipSegment>) {
    if (segments.isEmpty()) {
      Paper.book(BOOK).delete(key)
    } else {
      Paper.book(BOOK).write(key, ArrayList(segments.sortedBy { it.startMs }))
    }
  }

  /** All stored segment lists keyed by segment key, including `local:` keys. */
  fun getAll(): Map<String, List<SkipSegment>> {
    return try {
      val result = LinkedHashMap<String, List<SkipSegment>>()
      for (key in Paper.book(BOOK).allKeys) {
        val list = get(key)
        if (list.isNotEmpty()) result[key] = list
      }
      result
    } catch (e: Exception) {
      Log.e(TAG, "Failed to read all segments", e)
      emptyMap()
    }
  }

  /** Deletes every stored segment, including `local:` keys. */
  fun clearAll() {
    Paper.book(BOOK).destroy()
  }
}
