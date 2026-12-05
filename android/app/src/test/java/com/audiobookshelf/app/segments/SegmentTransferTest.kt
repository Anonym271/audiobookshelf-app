package com.audiobookshelf.app.segments

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentTransferTest {
  private fun seg(id: String, s: Long, e: Long) = SkipSegment(id, s, e, 0L)

  private fun counter(): () -> String {
    var n = 0
    return { "new${++n}" }
  }

  private val header = "\"format\":\"abs-skip-segments\",\"version\":1"

  private fun ok(r: SegmentTransfer.ParseResult) = r as SegmentTransfer.ParseResult.Ok

  // --- export ---

  @Test fun export_onlyServerKeys() {
    val all = mapOf(
        "server:a:b" to listOf(seg("1", 1_000, 2_000), seg("2", 3_000, 4_000)),
        "local:x:y" to listOf(seg("3", 1_000, 2_000)),
        "server:c:d" to emptyList())
    val r = SegmentTransfer.buildExport(all, 123L)
    assertEquals(1, r.episodes)
    assertEquals(2, r.segments)
    assertEquals(1, r.skippedLocalEpisodes)
    assertTrue(r.json.contains("\"format\":\"abs-skip-segments\""))
    assertTrue(r.json.contains("\"version\":1"))
    assertFalse(r.json.contains("local:"))
  }

  @Test fun roundTrip_exportThenParse() {
    val m = mapOf(
        "server:a:b" to listOf(seg("1", 1_000, 2_000), seg("2", 3_000, 4_000)),
        "server:c:d" to listOf(seg("3", 5_000, 9_000)),
        "local:x:y" to listOf(seg("4", 1_000, 2_000)))
    val r = ok(SegmentTransfer.parse(SegmentTransfer.buildExport(m, 5L).json, 0))
    assertEquals(m.filterKeys { it.startsWith("server:") }, r.episodes)
    assertEquals(0, r.invalidCount)
  }

  // --- parse failures ---

  @Test fun parse_notJson() =
      assertEquals(SegmentTransfer.ParseResult.Failure(SegmentTransfer.FailureReason.NOT_JSON), SegmentTransfer.parse("not json {", 0))

  @Test fun parse_emptyString() =
      assertEquals(SegmentTransfer.ParseResult.Failure(SegmentTransfer.FailureReason.NOT_JSON), SegmentTransfer.parse("", 0))

  @Test fun parse_wrongFormat() =
      assertEquals(
          SegmentTransfer.ParseResult.Failure(SegmentTransfer.FailureReason.WRONG_FORMAT),
          SegmentTransfer.parse("{\"format\":\"other\",\"version\":1,\"episodes\":{}}", 0))

  @Test fun parse_newerVersion() =
      assertEquals(
          SegmentTransfer.ParseResult.Failure(SegmentTransfer.FailureReason.UNSUPPORTED_VERSION),
          SegmentTransfer.parse("{\"format\":\"abs-skip-segments\",\"version\":2,\"episodes\":{}}", 0))

  @Test fun parse_dropsInvalidEntries() {
    val json = "{$header,\"episodes\":{" +
        "\"server:a:b\":[" +
        "{\"id\":\"n\",\"startMs\":-5,\"endMs\":5000,\"createdAt\":1}," +
        "{\"id\":\"s\",\"startMs\":1000,\"endMs\":1050,\"createdAt\":1}," +
        "{\"id\":\"ok\",\"startMs\":1000,\"endMs\":5000,\"createdAt\":1}]," +
        "\"local:x:y\":[" +
        "{\"id\":\"l1\",\"startMs\":1000,\"endMs\":5000,\"createdAt\":1}," +
        "{\"id\":\"l2\",\"startMs\":6000,\"endMs\":9000,\"createdAt\":1}]}}"
    val r = ok(SegmentTransfer.parse(json, 0))
    assertEquals(mapOf("server:a:b" to listOf(SkipSegment("ok", 1_000, 5_000, 1))), r.episodes)
    assertEquals(4, r.invalidCount)
  }

  @Test fun parse_noUsableSegments() {
    val allInvalid = "{$header,\"episodes\":{\"server:a:b\":[{\"id\":\"n\",\"startMs\":-5,\"endMs\":5000}]}}"
    val empty = "{$header,\"episodes\":{}}"
    val expected = SegmentTransfer.ParseResult.Failure(SegmentTransfer.FailureReason.NO_USABLE_SEGMENTS)
    assertEquals(expected, SegmentTransfer.parse(allInvalid, 0))
    assertEquals(expected, SegmentTransfer.parse(empty, 0))
  }

  @Test fun parse_repairsMissingFields() {
    val json = "{$header,\"episodes\":{\"server:a:b\":[{\"startMs\":1000,\"endMs\":5000}]}}"
    val r = ok(SegmentTransfer.parse(json, 777L, counter()))
    assertEquals(listOf(SkipSegment("new1", 1_000, 5_000, 777L)), r.episodes["server:a:b"])
    assertEquals(0, r.invalidCount)
  }

  @Test fun parse_duplicateIdsInFileGetFreshIds() {
    val json = "{$header,\"episodes\":{" +
        "\"server:a:b\":[{\"id\":\"d\",\"startMs\":1000,\"endMs\":5000,\"createdAt\":1}]," +
        "\"server:c:d\":[{\"id\":\"d\",\"startMs\":1000,\"endMs\":5000,\"createdAt\":1}]}}"
    val r = ok(SegmentTransfer.parse(json, 0, counter()))
    val ids = r.episodes.values.flatten().map { it.id }
    assertEquals(2, ids.size)
    assertEquals(2, ids.toSet().size)
  }

  // --- merge ---

  @Test fun merge_addsDisjoint() {
    val r = SegmentTransfer.merge(listOf(seg("a", 10_000, 20_000)), listOf(seg("b", 30_000, 40_000)))
    assertEquals(2, r.segments.size)
    assertEquals(1, r.added)
    assertEquals(0, r.skipped)
  }

  @Test fun merge_skipsFullyCovered() {
    val existing = listOf(seg("a", 10_000, 20_000))
    val r = SegmentTransfer.merge(existing, listOf(seg("b", 12_000, 18_000), seg("c", 10_000, 20_000)))
    assertEquals(0, r.added)
    assertEquals(2, r.skipped)
    assertEquals(existing, r.segments)
  }

  @Test fun merge_addsPartialOverlap() {
    val r = SegmentTransfer.merge(listOf(seg("a", 10_000, 20_000)), listOf(seg("b", 15_000, 25_000)))
    assertEquals(1, r.added)
    assertEquals(2, r.segments.size)
  }

  @Test fun merge_idCollisionGetsFreshId() {
    val existing = seg("a", 10_000, 20_000)
    val r = SegmentTransfer.merge(listOf(existing), listOf(seg("a", 30_000, 40_000)), counter())
    assertEquals(1, r.added)
    assertEquals(existing, r.segments.first { it.startMs == 10_000L })
    assertEquals("new1", r.segments.first { it.startMs == 30_000L }.id)
  }

  @Test fun merge_idempotent() {
    val e = listOf(seg("a", 10_000, 20_000))
    val i = listOf(seg("b", 15_000, 25_000), seg("c", 30_000, 40_000))
    val first = SegmentTransfer.merge(e, i, counter())
    val second = SegmentTransfer.merge(first.segments, i, counter())
    assertEquals(0, second.added)
    assertEquals(first.segments, second.segments)
  }

  @Test fun merge_sortedByStart() {
    val r = SegmentTransfer.merge(listOf(seg("a", 30_000, 40_000)), listOf(seg("b", 10_000, 20_000), seg("c", 50_000, 60_000)))
    assertEquals(listOf(10_000L, 30_000L, 50_000L), r.segments.map { it.startMs })
  }

  // --- readLimited / robustness ---
  @Test fun readLimited_underLimit() {
    val r = SegmentTransfer.readLimited(java.io.ByteArrayInputStream(ByteArray(5)), 10)
    assertEquals(5, r!!.size)
  }

  @Test fun readLimited_exactlyAtLimit() {
    val r = SegmentTransfer.readLimited(java.io.ByteArrayInputStream(ByteArray(10)), 10)
    assertEquals(10, r!!.size)
  }

  @Test fun readLimited_overLimit() {
    assertEquals(null, SegmentTransfer.readLimited(java.io.ByteArrayInputStream(ByteArray(11)), 10))
  }

  @Test fun parse_deeplyNestedDoesNotThrow() {
    val r = SegmentTransfer.parse("[".repeat(100_000), 0L)
    assertTrue(r is SegmentTransfer.ParseResult.Failure)
  }
}
