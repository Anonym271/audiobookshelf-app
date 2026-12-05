package com.audiobookshelf.app.segments

/** A locally stored time range (in milliseconds) that playback should skip. */
data class SkipSegment(
    var id: String = "",
    var startMs: Long = 0L,
    var endMs: Long = 0L,
    var createdAt: Long = 0L
)
