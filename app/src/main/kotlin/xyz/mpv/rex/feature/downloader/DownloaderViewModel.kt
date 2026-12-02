package xyz.mpv.rex.feature.downloader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

sealed interface ExtractionUiState {
  data object Idle : ExtractionUiState
  data object Loading : ExtractionUiState
  data class Loaded(
    val info: ExtractedVideoInfo,
    val selectedOption: VideoFormatOption,
    val thumbnailBitmap: Bitmap? = null,
  ) : ExtractionUiState
  data class Error(val message: String) : ExtractionUiState
}

class DownloaderViewModel : ViewModel(), KoinComponent {
  private val extractor: YouTubeExtractor by inject()
  private val downloadRepository: DownloadRepository by inject()
  private val okHttpClient: OkHttpClient by inject()

  val downloads: StateFlow<List<DownloadTask>> = downloadRepository.tasks

  private val _urlInput = MutableStateFlow("")
  val urlInput: StateFlow<String> = _urlInput.asStateFlow()

  private val _extractionState = MutableStateFlow<ExtractionUiState>(ExtractionUiState.Idle)
  val extractionState: StateFlow<ExtractionUiState> = _extractionState.asStateFlow()

  private var fetchJob: Job? = null

  fun onUrlChanged(newUrl: String) {
    _urlInput.value = newUrl
    if (newUrl.isBlank() && _extractionState.value is ExtractionUiState.Error) {
      _extractionState.value = ExtractionUiState.Idle
    }
  }

  fun clearUrl() {
    fetchJob?.cancel()
    _urlInput.value = ""
    _extractionState.value = ExtractionUiState.Idle
  }

  /**
   * Automatically load a copied YouTube link when the Downloader tab is opened.
   * Ignore unrelated clipboard text and avoid re-fetching the video already
   * shown (or currently being extracted).
   */
  fun loadClipboardUrl(copiedText: String) {
    val candidate = copiedText.trim()
    val candidateVideoId = extractor.extractVideoId(candidate) ?: return

    val currentVideoId = when (val state = _extractionState.value) {
      is ExtractionUiState.Loaded -> state.info.videoId
      is ExtractionUiState.Loading -> extractor.extractVideoId(_urlInput.value)
      else -> null
    }

    if (currentVideoId == candidateVideoId) {
      _urlInput.value = candidate
      return
    }

    fetchVideoInfo(candidate)
  }

  fun fetchVideoInfo(explicitUrl: String? = null) {
    val targetUrl = (explicitUrl ?: _urlInput.value).trim()
    if (targetUrl.isBlank()) {
      _extractionState.value = ExtractionUiState.Error("Paste a YouTube video or Shorts URL first.")
      return
    }
    if (explicitUrl != null) {
      _urlInput.value = explicitUrl
    }

    fetchJob?.cancel()
    fetchJob = viewModelScope.launch {
      _extractionState.value = ExtractionUiState.Loading
      val result = extractor.extract(targetUrl)
      result.fold(
        onSuccess = { info ->
          val defaultOption = info.formats.firstOrNull { !it.isAudioOnly && (it.height ?: 0) <= 1080 }
            ?: info.formats.first()
          _extractionState.value = ExtractionUiState.Loaded(
            info = info,
            selectedOption = defaultOption,
            thumbnailBitmap = null,
          )
          // Load thumbnail in background
          info.thumbnailUrl?.let { thumbUrl ->
            val bmp = loadBitmap(thumbUrl)
            if (bmp != null) {
              val current = _extractionState.value
              if (current is ExtractionUiState.Loaded && current.info.videoId == info.videoId) {
                _extractionState.value = current.copy(thumbnailBitmap = bmp)
              }
            }
          }
        },
        onFailure = { error ->
          _extractionState.value = ExtractionUiState.Error(
            error.localizedMessage ?: "Failed to fetch video formats."
          )
        },
      )
    }
  }

  fun selectFormatOption(option: VideoFormatOption) {
    val current = _extractionState.value
    if (current is ExtractionUiState.Loaded) {
      _extractionState.value = current.copy(selectedOption = option)
    }
  }

  fun startSelectedDownload(): DownloadTask? {
    val current = _extractionState.value as? ExtractionUiState.Loaded ?: return null
    return downloadRepository.enqueueDownload(current.info, current.selectedOption)
  }

  fun cancelDownload(taskId: String) = downloadRepository.cancelDownload(taskId)

  fun retryDownload(taskId: String) = downloadRepository.retryDownload(taskId)

  fun removeDownload(taskId: String) = downloadRepository.removeDownload(taskId)

  private suspend fun loadBitmap(url: String): Bitmap? = withContext(Dispatchers.IO) {
    runCatching {
      val req = Request.Builder().url(url).build()
      okHttpClient.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) return@runCatching null
        resp.body?.byteStream()?.use { stream ->
          BitmapFactory.decodeStream(stream)
        }
      }
    }.getOrNull()
  }
}
