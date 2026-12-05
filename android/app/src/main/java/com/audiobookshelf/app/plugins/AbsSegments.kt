package com.audiobookshelf.app.plugins

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.audiobookshelf.app.MainActivity
import com.audiobookshelf.app.segments.SegmentBackup
import com.audiobookshelf.app.segments.SegmentEventListener
import com.audiobookshelf.app.segments.SegmentEvents
import com.audiobookshelf.app.segments.SegmentSkipManager
import com.audiobookshelf.app.segments.SegmentTransfer
import com.audiobookshelf.app.segments.SkipSegment
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import androidx.activity.result.ActivityResult
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val MAX_IMPORT_BYTES = 5 * 1024 * 1024

@CapacitorPlugin(name = "AbsSegments")
class AbsSegments : Plugin() {
  private val jacksonMapper = jacksonObjectMapper()
  private lateinit var mainActivity: MainActivity
  private var pendingImport: SegmentTransfer.ParseResult.Ok? = null

  override fun load() {
    mainActivity = activity as MainActivity
    SegmentEvents.listener =
        object : SegmentEventListener {
          override fun onSegmentSkipped(segmentId: String, fromMs: Long, toMs: Long) {
            val ret = JSObject()
            ret.put("segmentId", segmentId)
            ret.put("fromMs", fromMs)
            ret.put("toMs", toMs)
            notifyListeners("onSegmentSkipped", ret)
          }

          override fun onInsideSegment(segmentId: String?) {
            val ret = JSObject()
            ret.put("segmentId", segmentId ?: JSObject.NULL)
            notifyListeners("onInsideSegment", ret)
          }

          override fun onSegmentsChanged(segments: List<SkipSegment>) {
            val ret = JSObject()
            ret.put("segments", segmentsToJson(segments))
            notifyListeners("onSegmentsChanged", ret)
          }

          override fun onPreviewEnded() {
            notifyListeners("onPreviewEnded", JSObject())
          }
        }
  }

  override fun handleOnDestroy() {
    SegmentEvents.listener = null
    super.handleOnDestroy()
  }

  private fun segmentsToJson(segments: List<SkipSegment>) =
      JSArray(jacksonMapper.writeValueAsString(segments))

  private fun segmentToJson(segment: SkipSegment) =
      JSObject(jacksonMapper.writeValueAsString(segment))

  /** Runs [block] on the main thread with the manager, or rejects when the player is not ready. */
  private fun withManager(call: PluginCall, block: (SegmentSkipManager) -> Unit) {
    Handler(Looper.getMainLooper()).post {
      if (!mainActivity.isPlayerNotificationServiceInitialized()) {
        call.reject("Player not ready")
        return@post
      }
      block(mainActivity.foregroundService.segmentSkipManager)
    }
  }

  @PluginMethod
  fun getSegments(call: PluginCall) {
    withManager(call) { manager ->
      val ret = JSObject()
      ret.put("segments", segmentsToJson(manager.segments()))
      ret.put("available", manager.isAvailable())
      ret.put("accurate", manager.isAccurate())
      ret.put("insideSegmentId", manager.insideSegmentId() ?: JSObject.NULL)
      call.resolve(ret)
    }
  }

  @PluginMethod
  fun getCurrentTimeMs(call: PluginCall) {
    withManager(call) {
      val ret = JSObject()
      ret.put("value", mainActivity.foregroundService.getCurrentTime())
      call.resolve(ret)
    }
  }

  // PluginCall.getLong() only accepts values stored as Long; millisecond values
  // that fit into an Int arrive as Integer (or Double), so read any Number.
  private fun msArg(call: PluginCall, name: String): Long? =
      (call.data.opt(name) as? Number)?.toLong()

  @PluginMethod
  fun addSegment(call: PluginCall) {
    val startMs = msArg(call, "startMs")
    val endMs = msArg(call, "endMs")
    withManager(call) { manager ->
      val segment = if (startMs != null && endMs != null) manager.add(startMs, endMs) else null
      resolveSegment(call, segment)
    }
  }

  @PluginMethod
  fun updateSegment(call: PluginCall) {
    val id = call.getString("id")
    val startMs = msArg(call, "startMs")
    val endMs = msArg(call, "endMs")
    withManager(call) { manager ->
      val segment =
          if (id != null && startMs != null && endMs != null) manager.update(id, startMs, endMs)
          else null
      resolveSegment(call, segment)
    }
  }

  private fun resolveSegment(call: PluginCall, segment: SkipSegment?) {
    if (segment == null) {
      call.reject("invalid")
      return
    }
    val ret = JSObject()
    ret.put("segment", segmentToJson(segment))
    call.resolve(ret)
  }

  @PluginMethod
  fun deleteSegment(call: PluginCall) {
    val id = call.getString("id")
    withManager(call) { manager ->
      if (id != null) manager.delete(id)
      call.resolve()
    }
  }

  @PluginMethod
  fun previewSegment(call: PluginCall) {
    val id = call.getString("id")
    withManager(call) { manager ->
      if (id != null) manager.previewSegment(id)
      call.resolve()
    }
  }

  @PluginMethod
  fun previewTransition(call: PluginCall) {
    val id = call.getString("id")
    withManager(call) { manager ->
      if (id != null) manager.previewTransition(id)
      call.resolve()
    }
  }

  @PluginMethod
  fun stopPreview(call: PluginCall) {
    withManager(call) { manager ->
      manager.stopPreview()
      call.resolve()
    }
  }

  @PluginMethod
  fun skipCurrentSegment(call: PluginCall) {
    withManager(call) { manager ->
      manager.skipCurrent()
      call.resolve()
    }
  }

  @PluginMethod
  fun undoLastSkip(call: PluginCall) {
    withManager(call) { manager ->
      manager.undoLastSkip()
      call.resolve()
    }
  }

  /** Reloads the manager from the store after a store-wide change, if a player is running. */
  private fun reloadManagerIfReady() {
    Handler(Looper.getMainLooper()).post {
      if (mainActivity.isPlayerNotificationServiceInitialized()) {
        mainActivity.foregroundService.segmentSkipManager.reloadFromStore()
      }
    }
  }

  private fun launchDialog(call: PluginCall, intent: Intent, callback: String) {
    try {
      startActivityForResult(call, intent, callback)
    } catch (e: ActivityNotFoundException) {
      call.reject("no_file_provider")
    }
  }

  @PluginMethod
  fun exportSegments(call: PluginCall) {
    val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    val intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
          addCategory(Intent.CATEGORY_OPENABLE)
          type = "application/json"
          putExtra(Intent.EXTRA_TITLE, "skip-segments-$date.json")
        }
    launchDialog(call, intent, "exportSegmentsResult")
  }

  @ActivityCallback
  private fun exportSegmentsResult(call: PluginCall?, result: ActivityResult) {
    if (call == null) return
    val uri = result.data?.data
    if (result.resultCode != Activity.RESULT_OK) {
      call.resolve(JSObject().put("cancelled", true))
      return
    }
    if (uri == null) {
      call.reject("write_failed")
      return
    }
    try {
      val export = SegmentBackup.export()
      val stream = activity.contentResolver.openOutputStream(uri, "wt")
      if (stream == null) {
        call.reject("write_failed")
        return
      }
      stream.use { it.write(export.json.toByteArray(Charsets.UTF_8)) }
      val ret = JSObject()
      ret.put("episodes", export.episodes)
      ret.put("segments", export.segments)
      ret.put("skippedLocalEpisodes", export.skippedLocalEpisodes)
      call.resolve(ret)
    } catch (e: Exception) {
      call.reject("write_failed")
    }
  }

  @PluginMethod
  fun pickImportFile(call: PluginCall) {
    pendingImport = null
    val intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
          addCategory(Intent.CATEGORY_OPENABLE)
          type = "*/*"
        }
    launchDialog(call, intent, "pickImportFileResult")
  }

  @ActivityCallback
  private fun pickImportFileResult(call: PluginCall?, result: ActivityResult) {
    if (call == null) return
    pendingImport = null
    val uri = result.data?.data
    if (result.resultCode != Activity.RESULT_OK) {
      call.resolve(JSObject().put("cancelled", true))
      return
    }
    if (uri == null) {
      call.reject("read_failed")
      return
    }
    var tooLarge = false
    val text =
        try {
          activity.contentResolver.openInputStream(uri)?.use {
            val bytes = SegmentTransfer.readLimited(it, MAX_IMPORT_BYTES)
            if (bytes == null) {
              tooLarge = true
              null
            } else {
              String(bytes, Charsets.UTF_8)
            }
          }
        } catch (e: Throwable) {
          null
        }
    if (tooLarge) {
      call.reject("wrong_format")
      return
    }
    if (text == null) {
      call.reject("read_failed")
      return
    }
    val result =
        try {
          SegmentTransfer.parse(text, System.currentTimeMillis())
        } catch (e: Throwable) {
          call.reject("read_failed")
          return
        }
    when (val parsed = result) {
      is SegmentTransfer.ParseResult.Failure ->
          call.reject(parsed.reason.name.lowercase(Locale.ROOT))
      is SegmentTransfer.ParseResult.Ok -> {
        pendingImport = parsed
        val ret = JSObject()
        ret.put("episodes", parsed.episodes.size)
        ret.put("segments", parsed.episodes.values.sumOf { it.size })
        ret.put("invalid", parsed.invalidCount)
        call.resolve(ret)
      }
    }
  }

  @PluginMethod
  fun applyImport(call: PluginCall) {
    val mode =
        when (call.getString("mode")) {
          "merge" -> SegmentBackup.ImportMode.MERGE
          "replace" -> SegmentBackup.ImportMode.REPLACE
          else -> null
        }
    val pending = pendingImport
    if (pending == null || mode == null) {
      call.reject("no_pending_import")
      return
    }
    pendingImport = null
    try {
      val summary = SegmentBackup.applyImport(pending, mode)
      val ret = JSObject()
      ret.put("episodes", summary.episodes)
      ret.put("added", summary.added)
      ret.put("skipped", summary.skipped)
      reloadManagerIfReady()
      call.resolve(ret)
    } catch (e: Exception) {
      reloadManagerIfReady()
      call.reject("write_failed")
    }
  }

  @PluginMethod
  fun deleteAllSegments(call: PluginCall) {
    try {
      SegmentBackup.deleteAll()
      reloadManagerIfReady()
      call.resolve()
    } catch (e: Exception) {
      reloadManagerIfReady()
      call.reject("write_failed")
    }
  }
}
