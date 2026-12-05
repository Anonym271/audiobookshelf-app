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

  /** Like [get] but lets Paper read errors propagate. */
  fun getStrict(key: String): List<SkipSegment> {
    val stored: ArrayList<SkipSegment>? = Paper.book(BOOK).read(key)
    return stored?.sortedBy { it.startMs } ?: emptyList()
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

  /** Like [getAll] but lets Paper read errors propagate, so callers never act on partial data. */
  fun getAllStrict(): Map<String, List<SkipSegment>> {
    val book = Paper.book(BOOK)
    val result = LinkedHashMap<String, List<SkipSegment>>()
    for (key in book.allKeys) {
      val stored: ArrayList<SkipSegment>? = book.read(key)
      val list = stored?.sortedBy { it.startMs } ?: emptyList()
      if (list.isNotEmpty()) result[key] = list
    }
    return result
  }

  /** Deletes every stored segment, including `local:` keys. */
  fun clearAll() {
    Paper.book(BOOK).destroy()
  }
}
