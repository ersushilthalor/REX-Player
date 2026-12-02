package xyz.mpv.rex.ui.player.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

data class VideoAnalysisContext(
  val title: String,
  val positionSec: Int,
  val durationSec: Int,
  val resolution: String?,
  val subtitleSnippet: String?,
  val frames: List<Bitmap>,
)

object VideoFrameExtractor {
  private const val TAG = "VideoFrameExtractor"
  private const val MAX_DIMENSION_PX = 720

  suspend fun captureContext(
    context: Context,
    title: String,
    positionSec: Int,
    durationSec: Int,
    sceneOnly: Boolean,
  ): VideoAnalysisContext = withContext(Dispatchers.IO) {
    val path = runCatching { MPVLib.getPropertyString("path") }.getOrNull()
    val width = runCatching { MPVLib.getPropertyInt("video-params/w") }.getOrNull()
    val height = runCatching { MPVLib.getPropertyInt("video-params/h") }.getOrNull()
    val subtitleText = runCatching { MPVLib.getPropertyString("sub-text") }
      .getOrNull()
      ?.trim()
      ?.takeIf { it.isNotBlank() }

    val resolution = if (width != null && height != null && width > 0 && height > 0) {
      "${width}x${height}"
    } else {
      null
    }

    val frames = mutableListOf<Bitmap>()

    // 1. Always try grabbing the exact current video frame from MPV first
    captureMpvScreenshotFrame(context)?.let { frames.add(it) }

    // 2. For multi-frame video description on local files/content URIs, sample across timeline
    if (!sceneOnly && !path.isNullOrBlank()) {
      val localFrames = extractFramesViaRetriever(context, path, durationSec, positionSec)
      localFrames.forEach { bmp ->
        if (frames.size < 4) {
          frames.add(bmp)
        } else {
          bmp.recycle()
        }
      }
    }

    VideoAnalysisContext(
      title = title.ifBlank { "Current Video" },
      positionSec = positionSec,
      durationSec = durationSec,
      resolution = resolution,
      subtitleSnippet = subtitleText,
      frames = frames,
    )
  }

  private fun captureMpvScreenshotFrame(context: Context): Bitmap? {
    val tempFile = File(context.cacheDir, "gemini_frame_${UUID.randomUUID()}.jpg")
    return try {
      MPVLib.command("screenshot-to-file", tempFile.absolutePath, "video")
      if (!tempFile.exists() || tempFile.length() == 0L) {
        return null
      }
      val raw = BitmapFactory.decodeFile(tempFile.absolutePath) ?: return null
      downscaleAndCompress(raw)
    } catch (e: Exception) {
      Log.w(TAG, "MPV screenshot capture unavailable: ${e.message}")
      null
    } finally {
      runCatching { tempFile.delete() }
    }
  }

  private fun extractFramesViaRetriever(
    context: Context,
    path: String,
    durationSec: Int,
    currentPositionSec: Int,
  ): List<Bitmap> {
    val uri = runCatching {
      when {
        path.startsWith("/") -> Uri.fromFile(File(path))
        path.startsWith("file://") || path.startsWith("content://") -> path.toUri()
        else -> return emptyList()
      }
    }.getOrNull() ?: return emptyList()

    val retriever = MediaMetadataRetriever()
    val result = mutableListOf<Bitmap>()
    try {
      if (uri.scheme == "file") {
        val f = File(uri.path ?: return emptyList())
        if (!f.exists()) return emptyList()
        retriever.setDataSource(f.absolutePath)
      } else {
        retriever.setDataSource(context, uri)
      }

      val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        ?: (durationSec * 1000L)
      if (durationMs <= 0L) return emptyList()

      val sampleFractions = listOf(0.15, 0.45, 0.75)
      for (fraction in sampleFractions) {
        val targetUs = (durationMs * fraction * 1000.0).toLong()
        // Avoid duplicating almost exact current frame if very close
        if (kotlin.math.abs((targetUs / 1_000_000L) - currentPositionSec) < 2L) continue
        val frame = retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        if (frame != null) {
          result.add(downscaleAndCompress(frame))
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "MediaMetadataRetriever frame extraction failed", e)
    } finally {
      runCatching { retriever.release() }
    }
    return result
  }

  private fun downscaleAndCompress(source: Bitmap): Bitmap {
    val maxDim = maxOf(source.width, source.height)
    val scaled = if (maxDim > MAX_DIMENSION_PX) {
      val ratio = MAX_DIMENSION_PX.toFloat() / maxDim.toFloat()
      val targetW = (source.width * ratio).toInt().coerceAtLeast(1)
      val targetH = (source.height * ratio).toInt().coerceAtLeast(1)
      Bitmap.createScaledBitmap(source, targetW, targetH, true).also {
        if (it !== source) source.recycle()
      }
    } else {
      source
    }

    val baos = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, 75, baos)
    val bytes = baos.toByteArray()
    val compressed = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    if (compressed != null && compressed !== scaled) {
      scaled.recycle()
      return compressed
    }
    return scaled
  }
}
