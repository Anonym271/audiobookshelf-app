package com.audiobookshelf.app.segments

interface SegmentEventListener {
  fun onSegmentSkipped(segmentId: String, fromMs: Long, toMs: Long)
  fun onInsideSegment(segmentId: String?)
  fun onSegmentsChanged(segments: List<SkipSegment>)
  fun onPreviewEnded()
}

/** Holder for the listener set by the plugin, so ClientEventEmitter stays untouched. */
object SegmentEvents {
  @Volatile var listener: SegmentEventListener? = null
}
