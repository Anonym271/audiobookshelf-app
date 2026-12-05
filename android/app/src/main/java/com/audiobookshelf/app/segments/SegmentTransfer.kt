package com.audiobookshelf.app.segments

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/** Pure logic for exporting, parsing and merging skip segments. No Android dependencies. */
object SegmentTransfer {
  const val FORMAT = "abs-skip-segments"
  const val VERSION = 1

  private const val SERVER_PREFIX = "server:"
  private val mapper = jacksonObjectMapper()

  data class ExportResult(
      val json: String,
      val episodes: Int,
      val segments: Int,
      val skippedLocalEpisodes: Int
  )

  enum class FailureReason {
    NOT_JSON,
    WRONG_FORMAT,
    UNSUPPORTED_VERSION,
    NO_USABLE_SEGMENTS
  }

  sealed class ParseResult {
    data class Ok(val episodes: Map<String, List<SkipSegment>>, val invalidCount: Int) :
        ParseResult()

    data class Failure(val reason: FailureReason) : ParseResult()
  }

  data class MergeResult(val segments: List<SkipSegment>, val added: Int, val skipped: Int)

  fun buildExport(all: Map<String, List<SkipSegment>>, exportedAtMs: Long): ExportResult {
    val f = JsonNodeFactory.instance
    val episodesNode = f.objectNode()
    var episodes = 0
    var segments = 0
    var skippedLocal = 0
    for ((key, list) in all) {
      if (list.isEmpty()) continue
      if (!key.startsWith(SERVER_PREFIX)) {
        if (key.startsWith("local:")) skippedLocal++
        continue
      }
      val arr = episodesNode.putArray(key)
      for (s in list) {
        arr.addObject()
            .put("id", s.id)
            .put("startMs", s.startMs)
            .put("endMs", s.endMs)
            .put("createdAt", s.createdAt)
      }
      episodes++
      segments += list.size
    }
    val root = f.objectNode()
    root.put("format", FORMAT)
    root.put("version", VERSION)
    root.put("exportedAt", exportedAtMs)
    root.set<JsonNode>("episodes", episodesNode)
    return ExportResult(mapper.writeValueAsString(root), episodes, segments, skippedLocal)
  }

  /** Reads at most [maxBytes] bytes; returns null when the stream holds more than that. */
  fun readLimited(stream: java.io.InputStream, maxBytes: Int): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
      val n = stream.read(buf)
      if (n < 0) break
      total += n
      if (total > maxBytes) return null
      out.write(buf, 0, n)
    }
    return out.toByteArray()
  }

  fun parse(
      json: String,
      nowMs: Long,
      newId: () -> String = { UUID.randomUUID().toString() }
  ): ParseResult {
    val root =
        try {
          mapper.readTree(json)
        } catch (e: Exception) {
          null
        } catch (e: StackOverflowError) {
          null
        }
    if (root == null || root.isMissingNode || root.isNull) {
      return ParseResult.Failure(FailureReason.NOT_JSON)
    }
    if (!root.isObject || root.get("format")?.asText() != FORMAT) {
      return ParseResult.Failure(FailureReason.WRONG_FORMAT)
    }
    val version = root.get("version")
    if (version == null || !version.isIntegralNumber) {
      return ParseResult.Failure(FailureReason.WRONG_FORMAT)
    }
    if (version.asLong() != VERSION.toLong()) {
      return ParseResult.Failure(FailureReason.UNSUPPORTED_VERSION)
    }
    val episodesNode = root.get("episodes")
    if (episodesNode == null || !episodesNode.isObject) {
      return ParseResult.Failure(FailureReason.WRONG_FORMAT)
    }

    val result = LinkedHashMap<String, List<SkipSegment>>()
    val usedIds = HashSet<String>()
    var invalid = 0
    for ((key, entries) in episodesNode.fields().asSequence().map { it.key to it.value }) {
      if (!entries.isArray) {
        invalid++
        continue
      }
      if (!key.startsWith(SERVER_PREFIX)) {
        invalid += entries.size()
        continue
      }
      val list = ArrayList<SkipSegment>()
      for (entry in entries) {
        val seg = parseEntry(entry, nowMs, usedIds, newId)
        if (seg == null) invalid++ else list.add(seg)
      }
      if (list.isNotEmpty()) result[key] = list
    }
    if (result.isEmpty()) return ParseResult.Failure(FailureReason.NO_USABLE_SEGMENTS)
    return ParseResult.Ok(result, invalid)
  }

  private fun parseEntry(
      entry: JsonNode,
      nowMs: Long,
      usedIds: MutableSet<String>,
      newId: () -> String
  ): SkipSegment? {
    if (!entry.isObject) return null
    val startNode = entry.get("startMs")
    val endNode = entry.get("endMs")
    if (startNode == null || endNode == null) return null
    if (!startNode.isIntegralNumber || !endNode.isIntegralNumber) return null
    val start = startNode.asLong()
    val end = endNode.asLong()
    if (start < 0) return null
    val (s, e) = SegmentLogic.normalize(start, end, 0L) ?: return null

    val idNode = entry.get("id")
    var id = if (idNode != null && idNode.isTextual) idNode.asText() else ""
    if (id.isBlank() || id in usedIds) {
      do {
        id = newId()
      } while (id in usedIds)
    }
    usedIds.add(id)
    val createdNode = entry.get("createdAt")
    val createdAt = if (createdNode != null && createdNode.isIntegralNumber) createdNode.asLong() else nowMs
    return SkipSegment(id, s, e, createdAt)
  }

  fun merge(
      existing: List<SkipSegment>,
      imported: List<SkipSegment>,
      newId: () -> String = { UUID.randomUUID().toString() }
  ): MergeResult {
    val result = ArrayList<SkipSegment>(existing)
    val usedIds = existing.mapTo(HashSet()) { it.id }
    var added = 0
    var skipped = 0
    for (s in imported) {
      if (result.any { it.startMs <= s.startMs && it.endMs >= s.endMs }) {
        skipped++
        continue
      }
      var id = s.id
      if (id.isBlank() || id in usedIds) {
        do {
          id = newId()
        } while (id in usedIds)
      }
      usedIds.add(id)
      result.add(s.copy(id = id))
      added++
    }
    return MergeResult(result.sortedBy { it.startMs }, added, skipped)
  }
}
