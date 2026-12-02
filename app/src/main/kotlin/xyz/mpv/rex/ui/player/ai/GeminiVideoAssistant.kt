package xyz.mpv.rex.ui.player.ai

import android.content.Context
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.content
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.UUID

sealed interface GeminiUiState {
  data object Idle : GeminiUiState
  data object Loading : GeminiUiState
  data class Streaming(val text: String) : GeminiUiState
  data class Success(val text: String) : GeminiUiState
  data class Error(val message: String) : GeminiUiState
}

data class GeminiChatMessage(
  val id: String = UUID.randomUUID().toString(),
  val isUser: Boolean,
  val text: String,
  val isStreaming: Boolean = false,
  val isError: Boolean = false,
)

class GeminiVideoAssistant(
  private val scope: CoroutineScope,
) {
  companion object {
    private const val TAG = "GeminiVideoAssistant"
    private const val MODEL_NAME = "gemini-3.8-flash"
    private const val INFERENCE_TIMEOUT_MS = 60_000L
  }

  private val model by lazy {
    Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(MODEL_NAME)
  }

  private val _uiState = MutableStateFlow<GeminiUiState>(GeminiUiState.Idle)
  val uiState: StateFlow<GeminiUiState> = _uiState.asStateFlow()

  private val _messages = MutableStateFlow<List<GeminiChatMessage>>(emptyList())
  val messages: StateFlow<List<GeminiChatMessage>> = _messages.asStateFlow()

  private val conversationHistory = mutableListOf<Content>()
  private var activeJob: Job? = null

  fun clearConversation() {
    activeJob?.cancel()
    conversationHistory.clear()
    _messages.value = emptyList()
    _uiState.value = GeminiUiState.Idle
  }

  fun describeVideo(
    context: Context,
    title: String,
    positionSec: Int,
    durationSec: Int,
    sceneOnly: Boolean,
  ) {
    val userPrompt = if (sceneOnly) {
      "Describe what is happening in the current video scene right now."
    } else {
      "Describe this video in detail, covering its setting, subjects, key events, and mood."
    }
    sendMultimodalPrompt(
      context = context,
      displayUserText = userPrompt,
      title = title,
      positionSec = positionSec,
      durationSec = durationSec,
      sceneOnly = sceneOnly,
      instructionPrompt = userPrompt,
    )
  }

  fun askQuestion(
    context: Context,
    question: String,
    title: String,
    positionSec: Int,
    durationSec: Int,
  ) {
    val trimmed = question.trim()
    if (trimmed.isBlank()) return
    sendMultimodalPrompt(
      context = context,
      displayUserText = trimmed,
      title = title,
      positionSec = positionSec,
      durationSec = durationSec,
      sceneOnly = false,
      instructionPrompt = trimmed,
    )
  }

  private fun sendMultimodalPrompt(
    context: Context,
    displayUserText: String,
    title: String,
    positionSec: Int,
    durationSec: Int,
    sceneOnly: Boolean,
    instructionPrompt: String,
  ) {
    activeJob?.cancel()
    activeJob = scope.launch {
      _uiState.value = GeminiUiState.Loading

      val userMsg = GeminiChatMessage(isUser = true, text = displayUserText)
      val assistantMsgId = UUID.randomUUID().toString()
      val placeholderAssistant = GeminiChatMessage(
        id = assistantMsgId,
        isUser = false,
        text = "",
        isStreaming = true,
      )
      _messages.update { it + userMsg + placeholderAssistant }

      val accumulated = StringBuilder()
      try {
        val videoCtx = VideoFrameExtractor.captureContext(
          context = context,
          title = title,
          positionSec = positionSec,
          durationSec = durationSec,
          sceneOnly = sceneOnly,
        )

        val metaBlock = buildString {
          appendLine("Video Title: ${videoCtx.title}")
          appendLine("Playback Timestamp: ${formatSec(videoCtx.positionSec)} / ${formatSec(videoCtx.durationSec)}")
          videoCtx.resolution?.let { appendLine("Resolution: $it") }
          videoCtx.subtitleSnippet?.let { appendLine("Current Subtitle Line: \"$it\"") }
          appendLine("Attached Visual Frames: ${videoCtx.frames.size}")
          appendLine()
          appendLine("User Request: $instructionPrompt")
          appendLine(
            "Respond clearly and helpfully based on the attached video frame(s) and playback metadata. " +
              "If a visual detail is unclear from the sampled frames, say so honestly."
          )
        }

        val turnContent = content("user") {
          videoCtx.frames.forEach { bitmap ->
            image(bitmap)
          }
          text(metaBlock)
        }

        val chat = model.startChat(history = conversationHistory.toList())
        withTimeout(INFERENCE_TIMEOUT_MS) {
          chat.sendMessageStream(turnContent).collect { chunk ->
            val piece = chunk.text.orEmpty()
            if (piece.isNotEmpty()) {
              accumulated.append(piece)
              val currentText = accumulated.toString()
              _uiState.value = GeminiUiState.Streaming(currentText)
              _messages.update { list ->
                list.map { msg ->
                  if (msg.id == assistantMsgId) {
                    msg.copy(text = currentText, isStreaming = true)
                  } else {
                    msg
                  }
                }
              }
            }
          }
        }

        videoCtx.frames.forEach { runCatching { it.recycle() } }

        val finalText = accumulated.toString().trim()
        if (finalText.isNotBlank()) {
          // Keep conversation history compact by retaining text context for older turns
          conversationHistory.add(content("user") { text("[$title @ ${formatSec(positionSec)}] $displayUserText") })
          conversationHistory.add(content("model") { text(finalText) })

          _uiState.value = GeminiUiState.Success(finalText)
          _messages.update { list ->
            list.map { msg ->
              if (msg.id == assistantMsgId) {
                msg.copy(text = finalText, isStreaming = false, isError = false)
              } else {
                msg
              }
            }
          }
        } else {
          val emptyMsg = "Gemini returned an empty response."
          _uiState.value = GeminiUiState.Error(emptyMsg)
          replaceMessageWithError(assistantMsgId, emptyMsg)
        }
      } catch (e: TimeoutCancellationException) {
        Log.e(TAG, "Gemini request timed out", e)
        val msg = "Request timed out after 60 seconds. Please check your connection and try again."
        _uiState.value = GeminiUiState.Error(msg)
        replaceMessageWithError(assistantMsgId, msg)
      } catch (e: CancellationException) {
        // Remove unfinished placeholder on cancellation and rethrow
        _messages.update { list -> list.filterNot { it.id == assistantMsgId && it.text.isBlank() } }
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Gemini video analysis failed", e)
        val msg = e.localizedMessage ?: "Failed to analyze video with Gemini."
        _uiState.value = GeminiUiState.Error(msg)
        replaceMessageWithError(assistantMsgId, msg)
      }
    }
  }

  private fun replaceMessageWithError(assistantMsgId: String, errorText: String) {
    _messages.update { list ->
      list.map { msg ->
        if (msg.id == assistantMsgId) {
          msg.copy(text = errorText, isStreaming = false, isError = true)
        } else {
          msg
        }
      }
    }
  }

  private fun formatSec(totalSec: Int): String {
    val safe = totalSec.coerceAtLeast(0)
    val h = safe / 3600
    val m = (safe % 3600) / 60
    val s = safe % 60
    return if (h > 0) {
      String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
      String.format(Locale.US, "%d:%02d", m, s)
    }
  }
}
