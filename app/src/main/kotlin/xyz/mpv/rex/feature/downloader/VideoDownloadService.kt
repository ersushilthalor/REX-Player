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
    // Bounded retries across all distinct YouTube extraction profiles.
    private const val MAX_STREAM_REFRESH_ATTEMPTS = 6
    private const val MAX_ALR_REDIRECTS = 3
    private const val CHUNK_SIZE_BYTES = 4L * 1024L * 1024L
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
    val triedClients = linkedSetOf<String>()
    val rejectedUrls = mutableSetOf<String>()
    var cleanupWorkDir = false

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
          val streamItag = if (isAudioStream) (activeTask.audioItag ?: 140) else activeTask.itag
          val currentClient = activeTask.playerClient.ifBlank { "ANDROID_VR" }

          if (streamUrl.isNullOrBlank()) {
            throw IllegalStateException(
              "The selected YouTube format is missing its ${if (isAudioStream) "audio" else "video"} stream URL."
            )
          }

          val isExpired = YouTubeUrlUtils.isUrlExpired(streamUrl)
          val alreadyRejected = streamUrl in rejectedUrls
          if (isExpired || alreadyRejected) {
            val reasonLabel = if (isExpired) "EXPIRED_URL" else "ALREADY_REJECTED"
            Log.w(
              TAG,
              "Pre-download refresh required ($reasonLabel): client=$currentClient itag=$streamItag " +
                "quality=${activeTask.qualityLabel} attempts=$refreshAttempts url=${YouTubeUrlUtils.sanitizeUrlForLog(streamUrl)}",
            )
            if (refreshAttempts >= MAX_STREAM_REFRESH_ATTEMPTS) {
              throw IllegalStateException(
                "Stream URL could not be refreshed ($reasonLabel) after $refreshAttempts attempts."
              )
            }
            if (alreadyRejected) {
              triedClients.add(currentClient)
            }
            val refreshed = refreshTaskStreams(
              task = activeTask,
              rejectedStatusCode = 403,
              diagnosis = if (isExpired) Http403Diagnosis.EXPIRED_URL else Http403Diagnosis.CLIENT_POLICY_REJECTED,
              triedClients = triedClients,
              attemptNumber = refreshAttempts + 1,
            )
            val newUrl = if (isAudioStream) refreshed.audioUrl else refreshed.videoUrl
            if (newUrl != null && newUrl in rejectedUrls) {
              throw IllegalStateException("Alternate client ${refreshed.playerClient} returned an already rejected stream URL.")
            }
            task = refreshed
            persistRefreshedTask(refreshed)
            refreshAttempts++
            continue
          }

          try {
            return downloadWithRangeAndResume(
              task = activeTask,
              url = streamUrl,
              streamItag = streamItag,
              targetFile = targetFile,
              baseDownloaded = baseDownloaded,
              knownTotalBytes = activeTask.totalBytes.takeIf { it > 0L } ?: knownTotalBytes,
              phaseLabel = phaseLabel,
            )
          } catch (e: HttpStatusException) {
            rejectedUrls.add(streamUrl)
            triedClients.add(currentClient)
            val expire = YouTubeUrlUtils.parseExpirationEpochSeconds(streamUrl)
            Log.w(
              TAG,
              "Stream HTTP failure: client=$currentClient itag=$streamItag quality=${activeTask.qualityLabel} " +
                "http=${e.statusCode} diagnosis=${e.diagnosis.name} sigCipher=${activeTask.hasSignatureCipher} " +
                "pot=${activeTask.poTokenApplied} expire=${expire ?: "none"} retry=$refreshAttempts/$MAX_STREAM_REFRESH_ATTEMPTS " +
                "body=\"${e.sanitizedBody.orEmpty()}\" url=${YouTubeUrlUtils.sanitizeUrlForLog(streamUrl)}",
            )

            if (e.statusCode !in setOf(401, 403, 410)) throw e

            if (e.diagnosis.isTerminalAuthOrPolicy) {
              throw IllegalStateException(
                "YouTube denied access (HTTP ${e.statusCode}: ${e.diagnosis.description}). " +
                  "This video requires sign-in, age verification, or an unavailable PO token.",
                e,
              )
            }

            if (refreshAttempts >= MAX_STREAM_REFRESH_ATTEMPTS) {
              throw IllegalStateException(
                "YouTube rejected this stream with HTTP ${e.statusCode} (${e.diagnosis.description}) " +
                  "after trying clients ${triedClients.joinToString(", ")}.",
                e,
              )
            }

            val refreshedTask = refreshTaskStreams(
              task = activeTask,
              rejectedStatusCode = e.statusCode,
              diagnosis = e.diagnosis,
              triedClients = triedClients,
              attemptNumber = refreshAttempts + 1,
            )
            val refreshedUrl = if (isAudioStream) refreshedTask.audioUrl else refreshedTask.videoUrl
            if (refreshedUrl != null && refreshedUrl in rejectedUrls) {
              throw IllegalStateException(
                "Fallback client ${refreshedTask.playerClient} returned an already rejected stream URL.",
                e,
              )
            }

            task = refreshedTask
            persistRefreshedTask(refreshedTask)
            refreshAttempts++
            Log.i(
              TAG,
              "Retrying ${if (isAudioStream) "audio" else "video"} stream with fallback=${refreshedTask.playerClient} " +
                "itag=${if (isAudioStream) refreshedTask.audioItag else refreshedTask.itag} " +
                "pot=${refreshedTask.poTokenApplied} retry=$refreshAttempts for video=${activeTask.videoId}",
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
      cleanupWorkDir = true
      postCompletedNotification(task.title, fileName, task.id.hashCode())
    } catch (_: CancellationException) {
      cleanupWorkDir = true
      downloadRepository.updateTask(task.id, persistToDisk = true) {
        it.copy(status = DownloadStatus.CANCELLED, speedBytesPerSec = 0L, errorMessage = "Cancelled")
      }
    } catch (e: Exception) {
      // Keep partial files in workDir when FAILED so the user can resume cleanly on Retry.
      Log.e(TAG, "Download failed for video=${task.videoId} client=${task.playerClient}", e)
      downloadRepository.updateTask(task.id, persistToDisk = true) {
        it.copy(
          status = DownloadStatus.FAILED,
          speedBytesPerSec = 0L,
          errorMessage = e.localizedMessage ?: "Download failed",
        )
      }
      postFailedNotification(task.title, e.localizedMessage ?: "Download failed", task.id.hashCode())
    } finally {
      if (cleanupWorkDir) {
        workDir.deleteRecursively()
      }
    }
  }

  private fun persistRefreshedTask(refreshedTask: DownloadTask) {
    downloadRepository.updateTask(refreshedTask.id, persistToDisk = true) { current ->
      current.copy(
        videoUrl = refreshedTask.videoUrl,
        audioUrl = refreshedTask.audioUrl,
        userAgent = refreshedTask.userAgent,
        playerClient = refreshedTask.playerClient,
        clientName = refreshedTask.clientName,
        clientVersion = refreshedTask.clientVersion,
        sendBrowserHeaders = refreshedTask.sendBrowserHeaders,
        visitorData = refreshedTask.visitorData,
        poTokenApplied = refreshedTask.poTokenApplied,
        hasSignatureCipher = refreshedTask.hasSignatureCipher,
        itag = refreshedTask.itag,
        audioItag = refreshedTask.audioItag,
        videoExpiresAtEpochSeconds = refreshedTask.videoExpiresAtEpochSeconds,
        audioExpiresAtEpochSeconds = refreshedTask.audioExpiresAtEpochSeconds,
        totalBytes = refreshedTask.totalBytes,
        qualityLabel = refreshedTask.qualityLabel,
        formatSubLabel = refreshedTask.formatSubLabel,
      )
    }
  }

  private suspend fun refreshTaskStreams(
    task: DownloadTask,
    rejectedStatusCode: Int,
    diagnosis: Http403Diagnosis,
    triedClients: Set<String>,
    attemptNumber: Int,
  ): DownloadTask {
    val requestedHeight = Regex("""(\d{3,4})p""")
      .find(task.qualityLabel)
      ?.groupValues
      ?.getOrNull(1)
      ?.toIntOrNull()

    val info = youtubeExtractor.extract(
      urlOrId = "https://www.youtube.com/watch?v=${task.videoId}",
      excludedProfiles = triedClients,
      validateStreams = true,
      preferredQualityHeight = requestedHeight,
      preferredIsAudioOnly = task.isAudioOnly,
    ).getOrElse { error ->
      throw IllegalStateException(
        "Stream refresh #$attemptNumber failed after HTTP $rejectedStatusCode (${diagnosis.description}): " +
          (error.localizedMessage ?: "no compatible alternate client available"),
        error,
      )
    }

    val candidates = info.formats.filter {
      it.isAudioOnly == task.isAudioOnly &&
        it.needsMuxing == task.needsMuxing &&
        it.containerExtension.equals(task.containerExtension, ignoreCase = true)
    }.ifEmpty {
      info.formats.filter { it.isAudioOnly == task.isAudioOnly }
    }

    if (candidates.isEmpty()) {
      throw IllegalStateException("YouTube no longer exposes a compatible ${task.containerExtension} format from ${info.playerClient}.")
    }

    val option = candidates.firstOrNull { it.itag == task.itag && task.itag > 0 }
      ?: candidates.firstOrNull { it.label.equals(task.qualityLabel, ignoreCase = true) }
      ?: requestedHeight?.let { height -> candidates.firstOrNull { it.height == height } }
      ?: requestedHeight?.let { height -> candidates.minByOrNull { abs((it.height ?: 0) - height) } }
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
      itag = option.itag,
      audioItag = option.audioItag,
      clientName = info.clientName,
      clientVersion = info.clientVersion,
      sendBrowserHeaders = info.sendBrowserHeaders,
      visitorData = info.visitorData,
      poTokenApplied = option.poTokenApplied || info.poTokenApplied,
      hasSignatureCipher = option.hasSignatureCipher,
      videoExpiresAtEpochSeconds = option.expiresAtEpochSeconds,
      audioExpiresAtEpochSeconds = option.audioExpiresAtEpochSeconds,
    )
  }

  private fun downloadWithRangeAndResume(
    task: DownloadTask,
    url: String,
    streamItag: Int,
    targetFile: File,
    baseDownloaded: Long,
    knownTotalBytes: Long,
    phaseLabel: String,
  ): Long {
    val metaFile = File(targetFile.parentFile, "${targetFile.name}.meta")
    val expectedIdentity = "${task.videoId}|$streamItag|${task.playerClient}"

    var currentStreamBytes = 0L
    var knownStreamTotal = YouTubeUrlUtils.parseRawQueryParams(
      runCatching { java.net.URI(url).rawQuery }.getOrNull(),
    )["clen"]?.toLongOrNull()?.takeIf { it > 0L } ?: 0L

    if (targetFile.exists() && metaFile.exists()) {
      val metaLines = runCatching { metaFile.readLines() }.getOrDefault(emptyList())
      val savedIdentity = metaLines.getOrNull(0)
      val savedTotal = metaLines.getOrNull(1)?.toLongOrNull() ?: 0L
      if (savedIdentity == expectedIdentity) {
        if (savedTotal > 0L) knownStreamTotal = savedTotal
        val onDisk = targetFile.length()
        if (knownStreamTotal > 0L && onDisk == knownStreamTotal) {
          Log.i(TAG, "Resumed completed partial stream: client=${task.playerClient} itag=$streamItag bytes=$onDisk")
          return onDisk
        } else if (knownStreamTotal in 1L until onDisk) {
          // Oversized partial file indicates corruption; restart cleanly.
          targetFile.delete()
          metaFile.delete()
        } else {
          currentStreamBytes = onDisk
          if (currentStreamBytes > 0L) {
            Log.i(TAG, "Resuming partial stream at offset=$currentStreamBytes/${knownStreamTotal} itag=$streamItag client=${task.playerClient}")
          }
        }
      } else {
        targetFile.delete()
        metaFile.delete()
      }
    } else if (targetFile.exists()) {
      targetFile.delete()
    }

    fun persistMeta(total: Long) {
      runCatching { metaFile.writeText("$expectedIdentity\n$total") }
    }
    if (knownStreamTotal > 0L) persistMeta(knownStreamTotal)

    var activeUrl = url
    var lastUpdateMs = 0L
    var windowStartMs = System.currentTimeMillis()
    var windowBytes = 0L

    while (true) {
      if (downloadRepository.isCancelled(task.id)) {
        throw CancellationException("Cancelled by user")
      }
      if (YouTubeUrlUtils.isUrlExpired(activeUrl)) {
        throw HttpStatusException(
          statusCode = 403,
          message = "Signed media URL expired before chunk at offset $currentStreamBytes",
          diagnosis = Http403Diagnosis.EXPIRED_URL,
          sanitizedBody = null,
        )
      }
      if (knownStreamTotal > 0L && currentStreamBytes >= knownStreamTotal) {
        break
      }

      val rangeEnd = if (knownStreamTotal > 0L) {
        minOf(currentStreamBytes + CHUNK_SIZE_BYTES - 1L, knownStreamTotal - 1L)
      } else {
        currentStreamBytes + CHUNK_SIZE_BYTES - 1L
      }
      val requestedChunkLen = rangeEnd - currentStreamBytes + 1L

      var alrHops = 0
      var chunkBytesRead = 0L
      var responseCode = 0
      var fullStreamNoRange = false

      while (true) {
        val reqBuilder = Request.Builder()
          .url(activeUrl)
          .header("User-Agent", task.userAgent.ifBlank { DEFAULT_YOUTUBE_USER_AGENT })
          .header("Accept", "*/*")
          .header("Accept-Encoding", "identity")
          .header("Cache-Control", "no-cache")
          .header("Range", "bytes=$currentStreamBytes-$rangeEnd")

        if (task.sendBrowserHeaders) {
          reqBuilder.header("Origin", "https://www.youtube.com")
          reqBuilder.header("Referer", "https://www.youtube.com/watch?v=${task.videoId}")
        }

        var followedRedirect = false
        okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
          responseCode = response.code
          val contentType = response.header("Content-Type")

          if (!response.isSuccessful) {
            val rawErr = runCatching {
              response.body.source().let { src ->
                src.request(1024L)
                src.buffer.clone().readUtf8(minOf(src.buffer.size, 1024L))
              }
            }.getOrNull()
            val sanitizedErr = YouTubeUrlUtils.sanitizeResponseSnippet(rawErr)
            val diagnosis = youtubeExtractor.diagnoseFailure(
              httpStatus = response.code,
              url = activeUrl,
              sanitizedBody = sanitizedErr,
              hasSignatureCipher = task.hasSignatureCipher,
              poTokenApplied = task.poTokenApplied,
              playerClient = task.playerClient,
            )
            throw HttpStatusException(
              statusCode = response.code,
              message = "HTTP ${response.code}: ${response.message}",
              diagnosis = diagnosis,
              sanitizedBody = sanitizedErr,
            )
          }

          if (contentType?.startsWith("text/html", ignoreCase = true) == true) {
            val snippet = YouTubeUrlUtils.sanitizeResponseSnippet(runCatching { response.body.string() }.getOrNull())
            val diagnosis = youtubeExtractor.diagnoseFailure(
              httpStatus = 403,
              url = activeUrl,
              sanitizedBody = snippet,
              hasSignatureCipher = task.hasSignatureCipher,
              poTokenApplied = task.poTokenApplied,
              playerClient = task.playerClient,
            )
            throw HttpStatusException(403, "YouTube returned HTML instead of media", diagnosis, snippet)
          }

          // Handle YouTube alr=yes plain-text redirect URL
          if (contentType?.startsWith("text/plain", ignoreCase = true) == true) {
            val redirectBody = runCatching { response.body.string().trim() }.getOrDefault("")
            if ((redirectBody.startsWith("https://") || redirectBody.startsWith("http://")) && alrHops < MAX_ALR_REDIRECTS) {
              activeUrl = redirectBody
              alrHops++
              followedRedirect = true
              return@use
            }
          }

          val contentRange = response.header("Content-Range")
          val totalFromHeader = parseTotalLengthFromHeaders(contentRange, response.header("Content-Length"))
          if (totalFromHeader != null && totalFromHeader > knownStreamTotal) {
            knownStreamTotal = totalFromHeader
            persistMeta(knownStreamTotal)
          }

          // Guard against servers ignoring Range when resuming mid-file: restart cleanly from byte 0.
          val appendMode = if (response.code == 200 && currentStreamBytes > 0L) {
            Log.w(TAG, "Server ignored Range header (HTTP 200 at offset=$currentStreamBytes); restarting stream cleanly from 0")
            currentStreamBytes = 0L
            fullStreamNoRange = true
            false
          } else {
            if (response.code == 200 && currentStreamBytes == 0L) {
              fullStreamNoRange = true
            }
            currentStreamBytes > 0L
          }

          val body = response.body
          val buffer = ByteArray(32 * 1024)
          val effectiveTotal = maxOf(knownTotalBytes, baseDownloaded + maxOf(knownStreamTotal, 0L))

          body.byteStream().use { input ->
            FileOutputStream(targetFile, appendMode).use { output ->
              while (true) {
                if (downloadRepository.isCancelled(task.id)) {
                  throw CancellationException("Cancelled by user")
                }
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                chunkBytesRead += read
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
        }
        if (!followedRedirect) break
      }

      if (knownStreamTotal > 0L && currentStreamBytes >= knownStreamTotal) break
      if (fullStreamNoRange && chunkBytesRead > 0L) break
      if (knownStreamTotal <= 0L && chunkBytesRead < requestedChunkLen) break
      if (chunkBytesRead == 0L) {
        throw IOException("Empty media chunk received at offset=$currentStreamBytes (http=$responseCode)")
      }
    }

    if (!targetFile.exists() || targetFile.length() <= 0L) {
      throw IOException("Downloaded media file is empty for itag=$streamItag")
    }

    Log.i(
      TAG,
      "Stream completed: client=${task.playerClient} itag=$streamItag quality=${task.qualityLabel} " +
        "downloadedBytes=${targetFile.length()} expectedBytes=${if (knownStreamTotal > 0L) knownStreamTotal else "unknown"}",
    )
    metaFile.delete()
    return targetFile.length()
  }

  private fun parseTotalLengthFromHeaders(contentRange: String?, contentLength: String?): Long? {
    if (!contentRange.isNullOrBlank()) {
      val slashIdx = contentRange.lastIndexOf('/')
      if (slashIdx >= 0 && slashIdx + 1 < contentRange.length) {
        val total = contentRange.substring(slashIdx + 1).trim().toLongOrNull()
        if (total != null && total > 0L) return total
      }
    }
    return contentLength?.toLongOrNull()?.takeIf { it > 0L }
  }

  private fun muxAudioAndVideo(
    videoFile: File,
    audioFile: File,
    outFile: File,
    outputFormat: Int,
  ) {
    if (!videoFile.exists() || videoFile.length() <= 0L) {
      throw IllegalStateException("Video track file is missing or empty before muxing")
    }
    if (!audioFile.exists() || audioFile.length() <= 0L) {
      throw IllegalStateException("Audio track file is missing or empty before muxing")
    }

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

      data class TrackMuxStats(val samples: Int, val firstPtsUs: Long, val lastPtsUs: Long)

      fun copyTrackSamples(
        extractor: MediaExtractor,
        trackIndex: Int,
        format: MediaFormat,
      ): TrackMuxStats {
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
        var samples = 0
        var firstPtsUs = Long.MIN_VALUE
        var lastPtsUs = -1L

        while (true) {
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

          val rawPts = extractor.sampleTime.coerceAtLeast(0L)
          val monotonicPts = if (lastPtsUs >= 0L && rawPts <= lastPtsUs) lastPtsUs + 1L else rawPts
          if (firstPtsUs == Long.MIN_VALUE) firstPtsUs = monotonicPts
          lastPtsUs = monotonicPts

          bufferInfo.offset = 0
          bufferInfo.size = size
          bufferInfo.presentationTimeUs = monotonicPts
          bufferInfo.flags = extractor.sampleFlags
          buffer.position(0)
          buffer.limit(size)
          muxerInstance.writeSampleData(trackIndex, buffer, bufferInfo)
          samples++
          extractor.advance()
        }

        return TrackMuxStats(samples = samples, firstPtsUs = firstPtsUs, lastPtsUs = lastPtsUs)
      }

      val videoStats = copyTrackSamples(videoExtractor, videoTrackIndex, selectedVideoFormat)
      val audioStats = copyTrackSamples(audioExtractor, audioTrackIndex, selectedAudioFormat)

      if (videoStats.samples <= 0 || audioStats.samples <= 0) {
        throw IllegalStateException(
          "Muxing produced incomplete tracks (videoSamples=${videoStats.samples}, audioSamples=${audioStats.samples})"
        )
      }

      muxerInstance.stop()
      if (!outFile.exists() || outFile.length() <= 0L) {
        throw IllegalStateException("Muxed output file is empty")
      }

      val videoDurMs = (videoStats.lastPtsUs - videoStats.firstPtsUs) / 1000L
      val audioDurMs = (audioStats.lastPtsUs - audioStats.firstPtsUs) / 1000L
      Log.i(
        TAG,
        "Mux completed: bytes=${outFile.length()} videoSamples=${videoStats.samples} (${videoDurMs}ms) " +
          "audioSamples=${audioStats.samples} (${audioDurMs}ms) avDriftMs=${abs(videoDurMs - audioDurMs)}",
      )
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

  private class HttpStatusException(
    val statusCode: Int,
    message: String,
    val diagnosis: Http403Diagnosis,
    val sanitizedBody: String?,
  ) : IOException(message)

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
