package xyz.mpv.rex.feature.downloader

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class DownloadRepository(
  private val context: Context,
  private val json: Json,
) {
  companion object {
    private const val TAG = "DownloadRepository"
    private const val STORAGE_FILE = "rex_downloads_history.json"
  }

  private val storageFile = File(context.filesDir, STORAGE_FILE)
  private val persistLock = Any()
  private val cancelledIds = ConcurrentHashMap.newKeySet<String>()

  private val _tasks = MutableStateFlow<List<DownloadTask>>(loadInitialTasks())
  val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

  private fun loadInitialTasks(): List<DownloadTask> =
    runCatching {
      if (!storageFile.exists()) return emptyList()
      val raw = storageFile.readText()
      if (raw.isBlank()) return emptyList()
      json.decodeFromString<List<DownloadTask>>(raw).map { task ->
        // Any task interrupted mid-flight when process died should show as failed/retryable
        if (task.status == DownloadStatus.DOWNLOADING || task.status == DownloadStatus.MUXING || task.status == DownloadStatus.QUEUED) {
          task.copy(
            status = DownloadStatus.FAILED,
            speedBytesPerSec = 0L,
            errorMessage = "Download interrupted. Tap Retry to resume.",
          )
        } else {
          task
        }
      }
    }.getOrElse { e ->
      Log.e(TAG, "Failed to read download history", e)
      emptyList()
    }

  private fun persist(list: List<DownloadTask>) {
    synchronized(persistLock) {
      runCatching {
        storageFile.writeText(json.encodeToString(list))
      }.onFailure { e ->
        Log.e(TAG, "Failed to persist download history", e)
      }
    }
  }

  fun enqueueDownload(info: ExtractedVideoInfo, option: VideoFormatOption): DownloadTask {
    val task = DownloadTask(
      id = UUID.randomUUID().toString(),
      videoId = info.videoId,
      title = info.title,
      channel = info.channel,
      thumbnailUrl = info.thumbnailUrl,
      qualityLabel = option.label,
      formatSubLabel = option.subLabel,
      videoUrl = option.videoUrl,
      audioUrl = option.audioUrl,
      isAudioOnly = option.isAudioOnly,
      needsMuxing = option.needsMuxing,
      containerExtension = option.containerExtension,
      totalBytes = option.contentLengthBytes ?: 0L,
      status = DownloadStatus.QUEUED,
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
    cancelledIds.remove(task.id)
    _tasks.update { current ->
      val updated = listOf(task) + current
      persist(updated)
      updated
    }
    startDownloadService()
    return task
  }

  fun retryDownload(taskId: String) {
    cancelledIds.remove(taskId)
    _tasks.update { current ->
      val updated = current.map { task ->
        if (task.id == taskId) {
          task.copy(
            status = DownloadStatus.QUEUED,
            speedBytesPerSec = 0L,
            errorMessage = null,
          )
        } else {
          task
        }
      }
      persist(updated)
      updated
    }
    startDownloadService()
  }

  fun cancelDownload(taskId: String) {
    cancelledIds.add(taskId)
    _tasks.update { current ->
      val updated = current.map { task ->
        if (task.id == taskId && (task.status == DownloadStatus.QUEUED || task.status == DownloadStatus.DOWNLOADING || task.status == DownloadStatus.MUXING)) {
          task.copy(
            status = DownloadStatus.CANCELLED,
            speedBytesPerSec = 0L,
            errorMessage = "Cancelled",
          )
        } else {
          task
        }
      }
      persist(updated)
      updated
    }
    cleanupTaskCache(taskId)
  }

  fun removeDownload(taskId: String) {
    cancelledIds.add(taskId)
    _tasks.update { current ->
      val updated = current.filterNot { it.id == taskId }
      persist(updated)
      updated
    }
    cleanupTaskCache(taskId)
  }

  private fun cleanupTaskCache(taskId: String) {
    runCatching {
      File(context.cacheDir, "dl_$taskId").deleteRecursively()
    }
  }

  fun isCancelled(taskId: String): Boolean = cancelledIds.contains(taskId)

  fun getTask(taskId: String): DownloadTask? = _tasks.value.firstOrNull { it.id == taskId }

  fun nextQueuedTask(): DownloadTask? = _tasks.value.lastOrNull { it.status == DownloadStatus.QUEUED }

  fun updateTask(taskId: String, persistToDisk: Boolean = false, transform: (DownloadTask) -> DownloadTask) {
    _tasks.update { current ->
      val updated = current.map { if (it.id == taskId) transform(it) else it }
      if (persistToDisk) {
        persist(updated)
      }
      updated
    }
  }

  private fun startDownloadService() {
    val intent = Intent(context, VideoDownloadService::class.java)
    ContextCompat.startForegroundService(context, intent)
  }
}
