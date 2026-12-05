package com.audiobookshelf.app.segments

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
