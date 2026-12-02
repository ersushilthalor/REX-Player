package xyz.mpv.rex.feature.downloader

import kotlinx.serialization.Serializable

@Serializable
data class VideoFormatOption(
  val itag: Int,
  val label: String,
  val subLabel: String,
  val mimeType: String,
  val qualityLabel: String,
  val width: Int? = null,
  val height: Int? = null,
  val fps: Int? = null,
  val bitrate: Long? = null,
  val contentLengthBytes: Long? = null,
  val videoUrl: String,
  val audioUrl: String? = null,
  val isAudioOnly: Boolean = false,
  val needsMuxing: Boolean = false,
  val containerExtension: String = "mp4",
)

@Serializable
data class ExtractedVideoInfo(
  val videoId: String,
  val sourceUrl: String,
  val title: String,
  val channel: String,
  val durationSeconds: Long,
  val thumbnailUrl: String?,
  val formats: List<VideoFormatOption>,
)

@Serializable
enum class DownloadStatus {
  QUEUED,
  DOWNLOADING,
  MUXING,
  COMPLETED,
  FAILED,
  CANCELLED,
}

@Serializable
data class DownloadTask(
  val id: String,
  val videoId: String,
  val title: String,
  val channel: String,
  val thumbnailUrl: String?,
  val qualityLabel: String,
  val formatSubLabel: String,
  val videoUrl: String,
  val audioUrl: String? = null,
  val isAudioOnly: Boolean = false,
  val needsMuxing: Boolean = false,
  val containerExtension: String = "mp4",
  val totalBytes: Long = 0L,
  val downloadedBytes: Long = 0L,
  val speedBytesPerSec: Long = 0L,
  val status: DownloadStatus = DownloadStatus.QUEUED,
  val outputUri: String? = null,
  val outputFileName: String? = null,
  val errorMessage: String? = null,
  val createdAtMs: Long = System.currentTimeMillis(),
) {
  val progressFraction: Float
    get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}
