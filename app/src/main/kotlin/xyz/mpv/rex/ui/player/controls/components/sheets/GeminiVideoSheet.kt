package xyz.mpv.rex.ui.player.controls.components.sheets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import xyz.mpv.rex.R
import xyz.mpv.rex.presentation.components.PlayerSheet
import xyz.mpv.rex.ui.player.ai.GeminiChatMessage
import xyz.mpv.rex.ui.player.ai.GeminiUiState
import xyz.mpv.rex.ui.player.ai.GeminiVideoAssistant
import xyz.mpv.rex.ui.theme.spacing

@Composable
fun GeminiVideoSheet(
  assistant: GeminiVideoAssistant,
  videoTitle: String,
  currentPositionSec: Int,
  durationSec: Int,
  onDismissRequest: () -> Unit,
) {
  val context = LocalContext.current
  val keyboardController = LocalSoftwareKeyboardController.current
  val uiState by assistant.uiState.collectAsState()
  val messages by assistant.messages.collectAsState()
  var questionText by rememberSaveable { mutableStateOf("") }
  val listState = rememberLazyListState()

  val isBusy = uiState is GeminiUiState.Loading || uiState is GeminiUiState.Streaming

  LaunchedEffect(messages.size, messages.lastOrNull()?.text?.length) {
    if (messages.isNotEmpty()) {
      listState.animateScrollToItem(messages.lastIndex)
    }
  }

  PlayerSheet(onDismissRequest = onDismissRequest) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = MaterialTheme.spacing.medium)
        .padding(bottom = MaterialTheme.spacing.medium),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      // Header
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          modifier = Modifier.weight(1f),
        ) {
          Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(38.dp),
          ) {
            Box(contentAlignment = Alignment.Center) {
              Icon(
                imageVector = Icons.Filled.AutoAwesome,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(20.dp),
              )
            }
          }
          Column {
            Text(
              text = stringResource(R.string.gemini_sheet_title),
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.Bold,
            )
            Text(
              text = videoTitle.ifBlank { stringResource(R.string.gemini_current_video) },
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
          if (messages.isNotEmpty()) {
            IconButton(
              onClick = { assistant.clearConversation() },
              modifier = Modifier.testTag("gemini_clear_chat_button"),
            ) {
              Icon(
                imageVector = Icons.Filled.DeleteSweep,
                contentDescription = stringResource(R.string.clear),
              )
            }
          }
          IconButton(
            onClick = onDismissRequest,
            modifier = Modifier.testTag("gemini_close_button"),
          ) {
            Icon(
              imageVector = Icons.Filled.Close,
              contentDescription = stringResource(R.string.generic_cancel),
            )
          }
        }
      }

      // Quick Actions Row
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Button(
          onClick = {
            keyboardController?.hide()
            assistant.describeVideo(
              context = context,
              title = videoTitle,
              positionSec = currentPositionSec,
              durationSec = durationSec,
              sceneOnly = false,
            )
          },
          enabled = !isBusy,
          modifier = Modifier
            .weight(1f)
            .height(48.dp)
            .testTag("gemini_describe_video_button"),
          shape = RoundedCornerShape(14.dp),
        ) {
          Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(
            text = stringResource(R.string.gemini_describe_video),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        FilledTonalButton(
          onClick = {
            keyboardController?.hide()
            assistant.describeVideo(
              context = context,
              title = videoTitle,
              positionSec = currentPositionSec,
              durationSec = durationSec,
              sceneOnly = true,
            )
          },
          enabled = !isBusy,
          modifier = Modifier
            .weight(1f)
            .height(48.dp)
            .testTag("gemini_analyze_scene_button"),
          shape = RoundedCornerShape(14.dp),
        ) {
          Icon(Icons.Filled.Movie, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(
            text = stringResource(R.string.gemini_analyze_scene),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      // Starter Question Chips
      val suggestions = listOf(
        stringResource(R.string.gemini_chip_summarize),
        stringResource(R.string.gemini_chip_key_points),
        stringResource(R.string.gemini_chip_whats_happening),
      )
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        suggestions.forEachIndexed { idx, prompt ->
          AssistChip(
            onClick = {
              if (!isBusy) {
                keyboardController?.hide()
                assistant.askQuestion(
                  context = context,
                  question = prompt,
                  title = videoTitle,
                  positionSec = currentPositionSec,
                  durationSec = durationSec,
                )
              }
            },
            label = { Text(prompt) },
            modifier = Modifier.testTag("gemini_suggestion_chip_$idx"),
          )
        }
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))

      // Messages List
      if (messages.isEmpty()) {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(16.dp),
          color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Text(
              text = stringResource(R.string.gemini_empty_title),
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
            )
            Text(
              text = stringResource(R.string.gemini_empty_subtitle),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      } else {
        LazyColumn(
          state = listState,
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 140.dp, max = 280.dp),
          contentPadding = PaddingValues(vertical = 4.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          items(messages, key = { it.id }) { msg ->
            GeminiMessageBubble(
              message = msg,
              onRetryLastQuestion = if (msg.isError) {
                {
                  val lastUserPrompt = messages.lastOrNull { it.isUser }?.text
                  if (!lastUserPrompt.isNullOrBlank()) {
                    assistant.askQuestion(
                      context = context,
                      question = lastUserPrompt,
                      title = videoTitle,
                      positionSec = currentPositionSec,
                      durationSec = durationSec,
                    )
                  }
                }
              } else null,
            )
          }
        }
      }

      // Input Box
      val submitQuestion: () -> Unit = {
        val q = questionText.trim()
        if (q.isNotBlank() && !isBusy) {
          questionText = ""
          keyboardController?.hide()
          assistant.askQuestion(
            context = context,
            question = q,
            title = videoTitle,
            positionSec = currentPositionSec,
            durationSec = durationSec,
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        OutlinedTextField(
          value = questionText,
          onValueChange = { questionText = it },
          modifier = Modifier
            .weight(1f)
            .testTag("gemini_question_input"),
          placeholder = { Text(stringResource(R.string.gemini_input_placeholder)) },
          singleLine = true,
          shape = RoundedCornerShape(16.dp),
          keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
          keyboardActions = KeyboardActions(onSend = { submitQuestion() }),
        )

        FilledIconButton(
          onClick = submitQuestion,
          enabled = questionText.isNotBlank() && !isBusy,
          modifier = Modifier
            .size(48.dp)
            .testTag("gemini_send_button"),
        ) {
          if (isBusy) {
            CircularProgressIndicator(
              modifier = Modifier.size(20.dp),
              strokeWidth = 2.dp,
              color = MaterialTheme.colorScheme.onPrimary,
            )
          } else {
            Icon(
              imageVector = Icons.AutoMirrored.Filled.Send,
              contentDescription = stringResource(R.string.gemini_send),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun GeminiMessageBubble(
  message: GeminiChatMessage,
  onRetryLastQuestion: (() -> Unit)? = null,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = if (message.isUser) Arrangement.End else Arrangement.Start,
  ) {
    Surface(
      shape = RoundedCornerShape(
        topStart = 16.dp,
        topEnd = 16.dp,
        bottomStart = if (message.isUser) 16.dp else 4.dp,
        bottomEnd = if (message.isUser) 4.dp else 16.dp,
      ),
      color = when {
        message.isError -> MaterialTheme.colorScheme.errorContainer
        message.isUser -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
      },
      border = if (!message.isUser && !message.isError) {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
      } else null,
      modifier = Modifier.widthIn(max = 460.dp),
    ) {
      Column(
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        if (message.text.isBlank() && message.isStreaming) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(
              text = stringResource(R.string.gemini_analyzing_video),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        } else {
          Text(
            text = message.text,
            style = MaterialTheme.typography.bodyMedium,
            color = when {
              message.isError -> MaterialTheme.colorScheme.onErrorContainer
              message.isUser -> MaterialTheme.colorScheme.onPrimaryContainer
              else -> MaterialTheme.colorScheme.onSurface
            },
          )
        }

        if (message.isError && onRetryLastQuestion != null) {
          TextButton(
            onClick = onRetryLastQuestion,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
          ) {
            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text(stringResource(R.string.generic_retry))
          }
        }
      }
    }
  }
}
