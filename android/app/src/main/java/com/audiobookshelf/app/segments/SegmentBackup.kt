package com.audiobookshelf.app.segments

import android.util.Log

/** Store-wide export, import and delete-all operations for skip segments. */
object SegmentBackup {
  data class ImportSummary(val episodes: Int, val added: Int, val skipped: Int)

  enum class ImportMode {
    MERGE,
    REPLACE
  }

  fun export(): SegmentTransfer.ExportResult {
    return SegmentTransfer.buildExport(SegmentStore.getAllStrict(), System.currentTimeMillis())
  }

  fun applyImport(parsed: SegmentTransfer.ParseResult.Ok, mode: ImportMode): ImportSummary {
    var added = 0
    var skipped = 0
    if (mode == ImportMode.REPLACE) {
      val snapshot = SegmentStore.getAllStrict()
      try {
        SegmentStore.clearAll()
        for ((key, imported) in parsed.episodes) {
          SegmentStore.put(key, imported)
          added += imported.size
        }
      } catch (e: Exception) {
        try {
          SegmentStore.clearAll()
          for ((key, old) in snapshot) SegmentStore.put(key, old)
        } catch (restoreError: Exception) {
          Log.e("SegmentBackup", "Failed to restore segments after failed replace", restoreError)
        }
        throw e
      }
    } else {
      for ((key, imported) in parsed.episodes) {
        val merged = SegmentTransfer.merge(SegmentStore.getStrict(key), imported)
        SegmentStore.put(key, merged.segments)
        added += merged.added
        skipped += merged.skipped
      }
    }
    return ImportSummary(parsed.episodes.size, added, skipped)
  }

  fun deleteAll() {
    SegmentStore.clearAll()
  }
}
