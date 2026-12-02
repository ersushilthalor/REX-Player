package xyz.mpv.rex.ui.player

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Reads the embedded Photon Camera lens map from a Special Video MP4.
 *
 * The map stores MediaExtractor track indexes for the 1x, 0.5x and optional
 * 3.5x video streams. Ordinary MP4 files do not contain this private track
 * marker and are therefore left untouched.
 */
internal object PhotonSpecialVideoDetector {
  private const val TAG = "PhotonSpecialVideo"
  private const val LENS_MAP_MIME = "application/x-photon-lens-map"
  private const val LENS_MAP_MAGIC = "PHOTON_SPECIAL_VIDEO_V1"
  private const val MAX_METADATA_BYTES = 64 * 1024

  data class LensTrackMap(
    val main: Int,
    val ultraWide: Int,
    val telephoto: Int,
    val videoTrackIndices: List<Int>,
  )

  fun detect(context: Context, uri: Uri): LensTrackMap? {
    val extractor = MediaExtractor()
    return try {
      when (uri.scheme?.lowercase()) {
        "content" -> extractor.setDataSource(context, uri, null)
        "file" -> extractor.setDataSource(uri.path ?: return null)
        null -> extractor.setDataSource(uri.toString())
        else -> return null
      }

      val videoTrackIndices = (0 until extractor.trackCount).filter { index ->
        extractor.getTrackFormat(index)
          .getString(MediaFormat.KEY_MIME)
          ?.startsWith("video/", ignoreCase = true) == true
      }
      if (videoTrackIndices.size < 2) return null

      val metadataTrack = (0 until extractor.trackCount).firstOrNull { index ->
        extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == LENS_MAP_MIME
      } ?: return null

      extractor.selectTrack(metadataTrack)
      val sampleSize = extractor.sampleSize
      if (sampleSize <= 0L || sampleSize > MAX_METADATA_BYTES) return null

      val buffer = ByteBuffer.allocateDirect(sampleSize.toInt())
      val bytesRead = extractor.readSampleData(buffer, 0)
      if (bytesRead <= 0) return null

      val bytes = ByteArray(bytesRead)
      buffer.position(0)
      buffer.get(bytes)
      parseMetadata(String(bytes, StandardCharsets.UTF_8), videoTrackIndices)
    } catch (error: Exception) {
      Log.w(TAG, "Unable to inspect media for Photon Special Video metadata: $uri", error)
      null
    } finally {
      runCatching { extractor.release() }
    }
  }

  internal fun parseMetadata(raw: String, videoTrackIndices: List<Int>): LensTrackMap? {
    val values = raw.lineSequence().mapNotNull { line ->
      val separator = line.indexOf('=')
      if (separator <= 0) null
      else line.substring(0, separator).trim() to line.substring(separator + 1).trim()
    }.toMap()

    if (values["magic"] != LENS_MAP_MAGIC) return null
    val main = values["main"]?.toIntOrNull() ?: return null
    val ultraWide = values["ultraWide"]?.toIntOrNull() ?: return null
    val telephoto = values["telephoto"]?.toIntOrNull() ?: -1

    if (main !in videoTrackIndices || ultraWide !in videoTrackIndices || main == ultraWide) return null
    if (telephoto >= 0 && (telephoto !in videoTrackIndices || telephoto == main || telephoto == ultraWide)) return null

    return LensTrackMap(main, ultraWide, telephoto, videoTrackIndices.sorted())
  }
}

enum class PhotonVideoLens {
  MAIN,
  ULTRA_WIDE,
  TELEPHOTO,
}

data class PhotonSpecialVideoPlaybackState(
  val isSpecialVideo: Boolean = false,
  val mainTrackId: Int? = null,
  val ultraWideTrackId: Int? = null,
  val telephotoTrackId: Int? = null,
  val activeTrackId: Int? = null,
  val activeLens: PhotonVideoLens = PhotonVideoLens.MAIN,
  val zoomRatio: Float = 1f,
)
