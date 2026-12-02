package xyz.mpv.rex.feature.downloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.koin.android.ext.android.inject
import xyz.mpv.rex.MainActivity
import xyz.mpv.rex.R
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class VideoDownloadService : Service() {
  companion object {
    private const val TAG = "VideoDownloadService"
    private const val CHANNEL_ID = "rex_video_downloads"
    private const val NOTIFICATION_ID = 4201
    private const val COMPLETED_NOTIFICATION_BASE_ID = 4300
    // Refresh at most once for each remaining YouTube player client.
    private const val MAX_STREAM_REFRESH_ATTEMPTS = 4
    // Fallback for API 26-27, where MediaExtractor.sampleSize is unavailable.
    private const val FALLBACK_MUX_SAMPLE_BUFFER_BYTES = 4 * 1024 * 1024
  }

  private val downloadRepository: DownloadRepository by inject()
  private val okHttpClient: OkHttpClient by inject()
  private val youtubeExtractor: YouTubeExtractor by inject()
  private val notificationManager by lazy {
    getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
  }

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val isProcessing = AtomicBoolean(false)
  private var activeJob: Job? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
    val initialNotification = buildProgressNotification(
      title = getString(R.string.downloader_notification_preparing),
      content = getString(R.string.downloader_notification_starting),
      progress = 0,
      indeterminate = true,
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(
        NOTIFICATION_ID,
        initialNotification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
      )
    } else {
      startForeground(NOTIFICATION_ID, initialNotification)
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (isProcessing.compareAndSet(false, true)) {
      activeJob = serviceScope.launch {
        try {
          processQueue()
        } finally {
          isProcessing.set(false)
          if (downloadRepository.nextQueuedTask() == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
          }
        }
      }
    }
    return START_NOT_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    activeJob?.cancel()
    serviceScope.cancel()
    super.onDestroy()
  }

  private suspend fun processQueue() {
    while (true) {
      val task = downloadRepository.nextQueuedTask() ?: break
      executeTask(task)
    }
  }

  private suspend fun executeTask(initialTask: DownloadTask) {
    var task = initialTask
    val workDir = File(cacheDir, "dl_${task.id}").apply { mkdirs() }
    val rawVideoFile = File(workDir, "video_part.${task.containerExtension}")
    val rawAudioFile = File(workDir, "audio_part.m4a")
    val muxedFile = File(workDir, "final.${task.containerExtension}")

    try {
      downloadRepository.updateTask(task.id, persistToDisk = true) {
        it.copy(status = DownloadStatus.DOWNLOADING, errorMessage = null)
      }

      suspend fun downloadStream(
        isAudioStream: Boolean,
        targetFile: File,
        baseDownloaded: Long,
        knownTotalBytes: Long,
        phaseLabel: String,
      ): Long {
        var refreshAttempts = 0

        while (true) {
          val activeTask = task
          val streamUrl = if (isAudioStream) activeTask.audioUrl else activeTask.videoUrl
          if (streamUrl.isNullOrBlank()) {
            throw IllegalStateException("The selected YouTube format is missing its ${if (isAudioStream) "audio" else "video"} stream URL.")
          }

          try {
            return probeOrDownload(
              task = activeTask,
              url = streamUrl,
              targetFile = targetFile,
              baseDownloaded = baseDownloaded,
              knownTotalBytes = activeTask.totalBytes.takeIf { it > 0L } ?: knownTotalBytes,
              phaseLabel = phaseLabel,
            )
          } catch (e: HttpStatusException) {
            if (e.statusCode !in setOf(401, 403, 410)) throw e
            if (refreshAttempts >= MAX_STREAM_REFRESH_ATTEMPTS) {
              throw IllegalStateException(
                "YouTube rejected this stream with HTTP ${e.statusCode} after trying alternate player clients. " +
                  "This video may require a valid PO token or a signed-in YouTube session.",
                e,
              )
            }

            // A 403/410 commonly means the signed media URL or its client is no
            // longer accepted. Exclude the previous client and fetch a new URL
            // using another supported player profile before retrying.
            val refreshedTask = refreshTaskStreams(activeTask, e.statusCode)
            task = refreshedTask
            downloadRepository.updateTask(task.id, persistToDisk = true) { current ->
              current.copy(
                videoUrl = refreshedTask.videoUrl,
                audioUrl = refreshedTask.audioUrl,
                userAgent = refreshedTask.userAgent,
                playerClient = refreshedTask.playerClient,
                totalBytes = refreshedTask.totalBytes,
                qualityLabel = refreshedTask.qualityLabel,
                formatSubLabel = refreshedTask.formatSubLabel,
              )
            }
            refreshAttempts++
            Log.i(
              TAG,
              "Retrying ${if (isAudioStream) "audio" else "video"} stream with " +
                "${refreshedTask.playerClient} after HTTP ${e.statusCode} for video ${activeTask.videoId}",
            )
          }
        }
      }

      if (task.needsMuxing && !task.audioUrl.isNullOrBlank()) {
        val videoSize = downloadStream(
          isAudioStream = false,
          targetFile = rawVideoFile,
          baseDownloaded = 0L,
          knownTotalBytes = task.totalBytes,
          phaseLabel = "Downloading video",
        )
        if (downloadRepository.isCancelled(task.id)) throw CancellationException("Cancelled")

        downloadStream(
          isAudioStream = true,
          targetFile = rawAudioFile,
          baseDownloaded = videoSize,
          knownTotalBytes = maxOf(task.totalBytes, videoSize + 1_000_000L),
          phaseLabel = "Downloading audio",
        )
        if (downloadRepository.isCancelled(task.id)) throw CancellationException("Cancelled")

        downloadRepository.updateTask(task.id, persistToDisk = false) {
          it.copy(status = DownloadStatus.MUXING, speedBytesPerSec = 0L)
        }
        updateNotification(
          title = task.title,
          content = getString(R.string.downloader_notification_muxing),
          progress = 98,
          indeterminate = true,
        )

        val muxFormat = if (task.containerExtension.equals("webm", ignoreCase = true) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
        } else {
          MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        }
        muxAudioAndVideo(rawVideoFile, rawAudioFile, muxedFile, muxFormat)
      } else {
        downloadStream(
          isAudioStream = false,
          targetFile = muxedFile,
          baseDownloaded = 0L,
          knownTotalBytes = task.totalBytes,
          phaseLabel = if (task.isAudioOnly) "Downloading audio" else "Downloading video",
        )
        if (downloadRepository.isCancelled(task.id)) throw CancellationException("Cancelled")
      }

      val safeName = sanitizeFilename("${task.title}_${task.qualityLabel}").take(80)
      val fileName = "$safeName.${task.containerExtension}"
      val mimeType = when {
        task.isAudioOnly -> "audio/mp4"
        task.containerExtension.equals("webm", ignoreCase = true) -> "video/webm"
        else -> "video/mp4"
      }

      val savedUri = saveFileToPublicDownloads(muxedFile, fileName, mimeType)

      val finalSize = muxedFile.length().takeIf { it > 0L } ?: task.totalBytes
      downloadRepository.updateTask(task.id, persistToDisk = true) {
        it.copy(
          status = DownloadStatus.COMPLETED,
          downloadedBytes = finalSize,
          totalBytes = finalSize,
          speedBytesPerSec = 0L,
          outputUri = savedUri,
          outputFileName = fileName,
          errorMessage = null,
        )
      }
      postCompletedNotification(task.title, fileName, task.id.hashCode())
    } catch (_: CancellationException) {
      downloadRepository.updateTask(task.id, persistToDisk = true) {
        it.copy(status = DownloadStatus.CANCELLED, speedBytesPerSec = 0L, errorMessage = "Cancelled")
      }
    } catch (e: Exception) {
      Log.e(TAG, "Download failed for ${task.title}", e)
      downloadRepository.updateTask(task.id, persistToDisk = true) {
        it.copy(
          status = DownloadStatus.FAILED,
          speedBytesPerSec = 0L,
          errorMessage = e.localizedMessage ?: "Download failed",
        )
      }
      postFailedNotification(task.title, e.localizedMessage ?: "Download failed", task.id.hashCode())
    } finally {
      workDir.deleteRecursively()
    }
  }

  private suspend fun refreshTaskStreams(task: DownloadTask, rejectedStatusCode: Int): DownloadTask {
    // Tasks saved by older app versions do not have a playerClient field.
    // Those versions always tried ANDROID_VR first, so skip it on first retry.
    val previousClient = task.playerClient.ifBlank { "ANDROID_VR" }
    val info = youtubeExtractor.extract(
      "https://www.youtube.com/watch?v=${task.videoId}",
      excludedProfiles = setOf(previousClient),
    ).getOrElse { error ->
      throw IllegalStateException(
        "YouTube rejected the previous stream (HTTP $rejectedStatusCode), and no alternate client returned a usable URL. " +
          "A PO-token/session check or video restriction may be preventing direct downloads: ${error.localizedMessage ?: "unknown extraction error"}",
        error,
      )
    }

    val candidates = info.formats.filter {
      it.isAudioOnly == task.isAudioOnly &&
        it.needsMuxing == task.needsMuxing &&
        it.containerExtension.equals(task.containerExtension, ignoreCase = true)
    }
    if (candidates.isEmpty()) {
      throw IllegalStateException("YouTube no longer exposes the selected ${task.containerExtension} format from ${info.playerClient}.")
    }

    val requestedHeight = Regex("""(\d{3,4})p""")
      .find(task.qualityLabel)
      ?.groupValues
      ?.getOrNull(1)
      ?.toIntOrNull()

    val option = candidates.firstOrNull { it.label.equals(task.qualityLabel, ignoreCase = true) }
      ?: requestedHeight?.let { height -> candidates.firstOrNull { it.height == height } }
      ?: requestedHeight?.let { height ->
        candidates.minByOrNull { abs((it.height ?: 0) - height) }
      }
      ?: candidates.maxByOrNull { it.bitrate ?: 0L }
      ?: throw IllegalStateException("No compatible YouTube format is available.")

    return task.copy(
      qualityLabel = option.label,
      formatSubLabel = option.subLabel,
      videoUrl = option.videoUrl,
      audioUrl = option.audioUrl,
      isAudioOnly = option.isAudioOnly,
      needsMuxing = option.needsMuxing,
      containerExtension = option.containerExtension,
      totalBytes = option.contentLengthBytes ?: task.totalBytes,
      userAgent = info.userAgent,
      playerClient = info.playerClient,
    )
  }

  private fun probeOrDownload(
    task: DownloadTask,
    url: String,
    targetFile: File,
    baseDownloaded: Long,
    knownTotalBytes: Long,
    phaseLabel: String,
  ): Long {
    val request = Request.Builder()
      .url(url)
      .header("User-Agent", task.userAgent.ifBlank { DEFAULT_YOUTUBE_USER_AGENT })
      .header("Referer", "https://www.youtube.com/watch?v=${task.videoId}")
      .header("Origin", "https://www.youtube.com")
      .header("Accept", "*/*")
      .header("Accept-Encoding", "identity")
      .header("Cache-Control", "no-cache")
      .build()

    okHttpClient.newCall(request).execute().use { response ->
      if (!response.isSuccessful) {
        throw HttpStatusException(response.code, "HTTP ${response.code}: ${response.message}")
      }
      val body = response.body ?: throw IllegalStateException("Empty download response")
      val contentLen = body.contentLength().takeIf { it > 0L } ?: 0L
      val effectiveTotal = maxOf(knownTotalBytes, baseDownloaded + contentLen)

      val buffer = ByteArray(32 * 1024)
      var currentStreamBytes = 0L
      var lastUpdateMs = 0L
      var windowStartMs = System.currentTimeMillis()
      var windowBytes = 0L

      body.byteStream().use { input ->
        FileOutputStream(targetFile).use { output ->
          while (true) {
            if (downloadRepository.isCancelled(task.id)) {
              throw CancellationException("Cancelled by user")
            }
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            currentStreamBytes += read
            windowBytes += read

            val now = System.currentTimeMillis()
            if (now - lastUpdateMs >= 400L) {
              val elapsedSec = ((now - windowStartMs).coerceAtLeast(1L)) / 1000.0
              val speed = (windowBytes / elapsedSec).toLong()
              val totalSoFar = baseDownloaded + currentStreamBytes
              val percent = if (effectiveTotal > 0L) {
                ((totalSoFar * 100L) / effectiveTotal).toInt().coerceIn(0, 99)
              } else {
                0
              }
              downloadRepository.updateTask(task.id, persistToDisk = false) {
                it.copy(
                  downloadedBytes = totalSoFar,
                  totalBytes = if (effectiveTotal > it.totalBytes) effectiveTotal else it.totalBytes,
                  speedBytesPerSec = speed,
                )
              }
              updateNotification(
                title = task.title,
                content = "$phaseLabel · $percent% (${formatSpeed(speed)})",
                progress = percent,
                indeterminate = effectiveTotal <= 0L,
              )
              lastUpdateMs = now
              if (now - windowStartMs >= 1500L) {
                windowStartMs = now
                windowBytes = 0L
              }
            }
          }
        }
      }
      return currentStreamBytes
    }
  }

  private fun muxAudioAndVideo(
    videoFile: File,
    audioFile: File,
    outFile: File,
    outputFormat: Int,
  ) {
    val videoExtractor = MediaExtractor()
    val audioExtractor = MediaExtractor()
    var muxer: MediaMuxer? = null

    try {
      videoExtractor.setDataSource(videoFile.absolutePath)
      audioExtractor.setDataSource(audioFile.absolutePath)

      val muxerInstance = MediaMuxer(outFile.absolutePath, outputFormat)
      muxer = muxerInstance

      var videoTrackIndex = -1
      var videoTrackFormat: MediaFormat? = null
      for (i in 0 until videoExtractor.trackCount) {
        val format = videoExtractor.getTrackFormat(i)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("video/")) {
          videoExtractor.selectTrack(i)
          videoTrackIndex = muxerInstance.addTrack(format)
          videoTrackFormat = format
          break
        }
      }

      var audioTrackIndex = -1
      var audioTrackFormat: MediaFormat? = null
      for (i in 0 until audioExtractor.trackCount) {
        val format = audioExtractor.getTrackFormat(i)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("audio/")) {
          audioExtractor.selectTrack(i)
          audioTrackIndex = muxerInstance.addTrack(format)
          audioTrackFormat = format
          break
        }
      }

      val selectedVideoFormat = videoTrackFormat
        ?: throw IllegalStateException("No video track found to mux")
      val selectedAudioFormat = audioTrackFormat
        ?: throw IllegalStateException("No audio track found to mux")

      muxerInstance.start()

      fun copyTrackSamples(
        extractor: MediaExtractor,
        trackIndex: Int,
        format: MediaFormat,
      ) {
        val maxInputSize = runCatching {
          if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(0)
          } else {
            0
          }
        }.getOrDefault(0)

        var buffer = ByteBuffer.allocateDirect(
          maxOf(FALLBACK_MUX_SAMPLE_BUFFER_BYTES, maxInputSize)
        )
        val bufferInfo = MediaCodec.BufferInfo()

        while (true) {
          // API 28+ exposes the exact compressed sample size before reading each frame.
          val sampleSize = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            extractor.sampleSize
          } else {
            -1L
          }
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && sampleSize < 0L) break
          if (sampleSize > Int.MAX_VALUE) {
            throw IllegalStateException("Media sample is too large to mux: $sampleSize bytes")
          }
          if (sampleSize > buffer.capacity().toLong()) {
            buffer = ByteBuffer.allocateDirect(sampleSize.toInt())
          }

          buffer.clear()
          val size = extractor.readSampleData(buffer, 0)
          if (size < 0) break

          bufferInfo.offset = 0
          bufferInfo.size = size
          bufferInfo.presentationTimeUs = extractor.sampleTime
          bufferInfo.flags = extractor.sampleFlags
          buffer.position(0)
          buffer.limit(size)
          muxerInstance.writeSampleData(trackIndex, buffer, bufferInfo)
          extractor.advance()
        }
      }

      copyTrackSamples(videoExtractor, videoTrackIndex, selectedVideoFormat)
      copyTrackSamples(audioExtractor, audioTrackIndex, selectedAudioFormat)

      muxerInstance.stop()
    } finally {
      runCatching { muxer?.release() }
      runCatching { videoExtractor.release() }
      runCatching { audioExtractor.release() }
    }
  }

  private fun saveFileToPublicDownloads(sourceFile: File, fileName: String, mimeType: String): String {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
        put(MediaStore.Downloads.MIME_TYPE, mimeType)
        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/REX Player")
        put(MediaStore.Downloads.IS_PENDING, 1)
      }
      val resolver = contentResolver
      val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: throw IllegalStateException("Could not create destination in Downloads")

      resolver.openOutputStream(uri)?.use { out ->
        FileInputStream(sourceFile).use { input ->
          input.copyTo(out, 64 * 1024)
        }
      } ?: throw IllegalStateException("Could not open Downloads output stream")

      values.clear()
      values.put(MediaStore.Downloads.IS_PENDING, 0)
      resolver.update(uri, values, null, null)
      return uri.toString()
    } else {
      @Suppress("DEPRECATION")
      val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "REX Player")
      dir.mkdirs()
      val dest = File(dir, fileName)
      sourceFile.copyTo(dest, overwrite = true)
      MediaScannerConnection.scanFile(this, arrayOf(dest.absolutePath), arrayOf(mimeType), null)
      return Uri.fromFile(dest).toString()
    }
  }

  private class HttpStatusException(val statusCode: Int, message: String) : IOException(message)

  private fun sanitizeFilename(raw: String): String =
    raw.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), "_").trim().ifBlank { "rex_download" }

  private fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0 KB/s"
    val kb = bytesPerSec / 1024.0
    return if (kb >= 1024.0) {
      String.format(java.util.Locale.US, "%.1f MB/s", kb / 1024.0)
    } else {
      String.format(java.util.Locale.US, "%.0f KB/s", kb)
    }
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel = NotificationChannel(
        CHANNEL_ID,
        getString(R.string.downloader_notification_channel_name),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = getString(R.string.downloader_notification_channel_desc)
      }
      notificationManager.createNotificationChannel(channel)
    }
  }

  private fun contentPendingIntent(): PendingIntent {
    val intent = Intent(this, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    return PendingIntent.getActivity(
      this,
      0,
      intent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
  }

  private fun buildProgressNotification(
    title: String,
    content: String,
    progress: Int,
    indeterminate: Boolean,
  ): Notification =
    NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_sys_download)
      .setContentTitle(title)
      .setContentText(content)
      .setOnlyAlertOnce(true)
      .setOngoing(true)
      .setProgress(100, progress, indeterminate)
      .setContentIntent(contentPendingIntent())
      .build()

  private fun updateNotification(title: String, content: String, progress: Int, indeterminate: Boolean) {
    notificationManager.notify(
      NOTIFICATION_ID,
      buildProgressNotification(title, content, progress, indeterminate),
    )
  }

  private fun postCompletedNotification(title: String, fileName: String, notifIdOffset: Int) {
    val notification = NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_sys_download_done)
      .setContentTitle(title)
      .setContentText(getString(R.string.downloader_notification_completed, fileName))
      .setAutoCancel(true)
      .setContentIntent(contentPendingIntent())
      .build()
    notificationManager.notify(COMPLETED_NOTIFICATION_BASE_ID + (notifIdOffset and 0xFF), notification)
  }

  private fun postFailedNotification(title: String, reason: String, notifIdOffset: Int) {
    val notification = NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_notify_error)
      .setContentTitle(title)
      .setContentText(reason)
      .setAutoCancel(true)
      .setContentIntent(contentPendingIntent())
      .build()
    notificationManager.notify(COMPLETED_NOTIFICATION_BASE_ID + (notifIdOffset and 0xFF), notification)
  }
}
