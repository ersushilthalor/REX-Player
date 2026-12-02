package xyz.mpv.rex.feature.downloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Hd
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import xyz.mpv.rex.R
import xyz.mpv.rex.presentation.Screen
import xyz.mpv.rex.ui.browser.LocalNavigationBarHeight
import xyz.mpv.rex.ui.browser.MainScreen
import xyz.mpv.rex.ui.browser.components.BrowserTopBar
import xyz.mpv.rex.ui.browser.components.ContentSurfaceContainer
import xyz.mpv.rex.ui.preferences.PreferencesScreen
import xyz.mpv.rex.ui.utils.LocalBackStack
import xyz.mpv.rex.utils.media.MediaUtils
import java.util.Locale

@Serializable
object DownloaderScreen : Screen {
  @OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
  @Composable
  override fun Content() {
    val context = LocalContext.current
    val backStack = LocalBackStack.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val vm: DownloaderViewModel = viewModel()

    val urlInput by vm.urlInput.collectAsState()
    val extractionState by vm.extractionState.collectAsState()
    val downloads by vm.downloads.collectAsState()

    val navigationBarHeight = LocalNavigationBarHeight.current
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) {
      MainScreen.scrollToTopRequest.collect { tabId ->
        if (tabId == "downloader") {
          scope.launch { listState.animateScrollToItem(0) }
        }
      }
    }

    // Detect a copied YouTube URL as soon as the Downloader tab is opened.
    // Only valid YouTube video/Shorts links are consumed; unrelated clipboard
    // content is left untouched.
    LaunchedEffect(context, vm) {
      val copiedText = runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard?.hasPrimaryClip() == true) {
          clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()
            ?.trim()
        } else {
          null
        }
      }.getOrNull()

      if (!copiedText.isNullOrBlank()) {
        vm.loadClipboardUrl(copiedText)
      }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
      ActivityResultContracts.RequestPermission()
    ) { _ ->
      // Foreground service still runs even if notification permission is declined; download was queued.
    }

    val enqueueDownloadWithPermissionCheck: () -> Unit = {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
      ) {
        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
      }
      val task = vm.startSelectedDownload()
      if (task != null) {
        Toast.makeText(
          context,
          context.getString(R.string.downloader_started_toast, task.qualityLabel),
          Toast.LENGTH_SHORT,
        ).show()
      }
    }

    val topAppBarState = rememberTopAppBarState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(topAppBarState)

    val contentSurfaceSheetColor = if (MaterialTheme.colorScheme.background == Color.Black) {
      Color.Black
    } else {
      MaterialTheme.colorScheme.surface
    }
    val contentSurfaceScaffoldColor = if (MaterialTheme.colorScheme.background == Color.Black) {
      Color.Black
    } else {
      MaterialTheme.colorScheme.surfaceContainer
    }

    Scaffold(
      modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
      containerColor = contentSurfaceScaffoldColor,
      topBar = {
        BrowserTopBar(
          title = stringResource(R.string.downloader),
          scrollBehavior = scrollBehavior,
          isInSelectionMode = false,
          selectedCount = 0,
          totalCount = 0,
          onCancelSelection = {},
          onSettingsClick = { backStack.add(PreferencesScreen) },
        )
      },
    ) { padding ->
      ContentSurfaceContainer(
        navigationBarHeight = navigationBarHeight,
        modifier = Modifier.padding(
          PaddingValues(
            start = padding.calculateStartPadding(LocalLayoutDirection.current),
            top = padding.calculateTopPadding(),
            end = padding.calculateEndPadding(LocalLayoutDirection.current),
            bottom = 0.dp,
          )
        ),
      ) {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .background(contentSurfaceSheetColor),
        ) {
          LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
          ) {
            item(key = "url_input_card") {
              UrlInputCard(
                urlInput = urlInput,
                isLoading = extractionState is ExtractionUiState.Loading,
                onUrlChange = vm::onUrlChanged,
                onPasteClick = {
                  val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                  val clipText = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().trim()
                  if (clipText.isNotEmpty()) {
                    vm.onUrlChanged(clipText)
                    if (clipText.contains("youtube.com", ignoreCase = true) || clipText.contains("youtu.be", ignoreCase = true)) {
                      keyboardController?.hide()
                      vm.fetchVideoInfo(clipText)
                    }
                  } else {
                    Toast.makeText(context, context.getString(R.string.downloader_clipboard_empty), Toast.LENGTH_SHORT).show()
                  }
                },
                onClearClick = vm::clearUrl,
                onFetchClick = {
                  keyboardController?.hide()
                  vm.fetchVideoInfo()
                },
              )
            }

            item(key = "extraction_result") {
              when (val state = extractionState) {
                is ExtractionUiState.Idle -> {
                  DownloaderHintCard()
                }
                is ExtractionUiState.Loading -> {
                  Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                  ) {
                    Row(
                      modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                      CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                      Column {
                        Text(
                          text = stringResource(R.string.downloader_fetching_title),
                          style = MaterialTheme.typography.titleSmall,
                          fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                          text = stringResource(R.string.downloader_fetching_subtitle),
                          style = MaterialTheme.typography.bodySmall,
                          color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                      }
                    }
                  }
                }
                is ExtractionUiState.Error -> {
                  Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)),
                  ) {
                    Row(
                      modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                      Icon(
                        Icons.Filled.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                      )
                      Column(modifier = Modifier.weight(1f)) {
                        Text(
                          text = stringResource(R.string.downloader_error_title),
                          style = MaterialTheme.typography.titleSmall,
                          fontWeight = FontWeight.Bold,
                          color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                          text = state.message,
                          style = MaterialTheme.typography.bodySmall,
                          color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                      }
                      FilledTonalButton(
                        onClick = { vm.fetchVideoInfo() },
                        modifier = Modifier.testTag("downloader_retry_fetch_button"),
                      ) {
                        Text(stringResource(R.string.generic_retry))
                      }
                    }
                  }
                }
                is ExtractionUiState.Loaded -> {
                  ExtractedVideoCard(
                    state = state,
                    onSelectOption = vm::selectFormatOption,
                    onDownloadClick = enqueueDownloadWithPermissionCheck,
                  )
                }
              }
            }

            item(key = "downloads_header") {
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Text(
                  text = stringResource(R.string.downloader_queue_header, downloads.size),
                  style = MaterialTheme.typography.titleMedium,
                  fontWeight = FontWeight.Bold,
                )
                if (downloads.any { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.MUXING || it.status == DownloadStatus.QUEUED }) {
                  Text(
                    text = stringResource(R.string.downloader_background_active),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                  )
                }
              }
            }

            if (downloads.isEmpty()) {
              item(key = "downloads_empty") {
                Surface(
                  modifier = Modifier.fillMaxWidth(),
                  shape = RoundedCornerShape(18.dp),
                  color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                  Column(
                    modifier = Modifier
                      .fillMaxWidth()
                      .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                  ) {
                    Icon(
                      imageVector = Icons.Filled.Download,
                      contentDescription = null,
                      modifier = Modifier.size(36.dp),
                      tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                    )
                    Text(
                      text = stringResource(R.string.downloader_no_downloads_title),
                      style = MaterialTheme.typography.titleSmall,
                      fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                      text = stringResource(R.string.downloader_no_downloads_subtitle),
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  }
                }
              }
            } else {
              items(downloads, key = { it.id }) { task ->
                DownloadTaskCard(
                  task = task,
                  onPlayClick = {
                    val uriStr = task.outputUri
                    if (!uriStr.isNullOrBlank()) {
                      MediaUtils.playFile(uriStr.toUri(), context, "downloader")
                    }
                  },
                  onCancelClick = { vm.cancelDownload(task.id) },
                  onRetryClick = { vm.retryDownload(task.id) },
                  onDeleteClick = { vm.removeDownload(task.id) },
                )
              }
            }

            item(key = "bottom_spacer") {
              Spacer(modifier = Modifier.height(24.dp))
            }
          }
        }
      }
    }
  }
}

@Composable
private fun UrlInputCard(
  urlInput: String,
  isLoading: Boolean,
  onUrlChange: (String) -> Unit,
  onPasteClick: () -> Unit,
  onClearClick: () -> Unit,
  onFetchClick: () -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(24.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.primaryContainer,
          modifier = Modifier.size(40.dp),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              imageVector = Icons.Filled.Download,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
          }
        }
        Column {
          Text(
            text = stringResource(R.string.downloader_card_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
          )
          Text(
            text = stringResource(R.string.downloader_card_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      OutlinedTextField(
        value = urlInput,
        onValueChange = onUrlChange,
        modifier = Modifier
          .fillMaxWidth()
          .testTag("downloader_url_input"),
        label = { Text(stringResource(R.string.downloader_url_label)) },
        placeholder = { Text(stringResource(R.string.downloader_url_placeholder)) },
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
        leadingIcon = {
          Icon(Icons.Filled.Link, contentDescription = null)
        },
        trailingIcon = {
          if (urlInput.isNotEmpty()) {
            IconButton(
              onClick = onClearClick,
              modifier = Modifier.testTag("downloader_clear_button"),
            ) {
              Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.clear))
            }
          }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onFetchClick() }),
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        OutlinedButton(
          onClick = onPasteClick,
          modifier = Modifier
            .weight(1f)
            .height(48.dp)
            .testTag("downloader_paste_button"),
          shape = RoundedCornerShape(14.dp),
        ) {
          Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.downloader_paste))
        }

        Button(
          onClick = onFetchClick,
          enabled = !isLoading && urlInput.isNotBlank(),
          modifier = Modifier
            .weight(1.3f)
            .height(48.dp)
            .testTag("downloader_fetch_button"),
          shape = RoundedCornerShape(14.dp),
        ) {
          Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.downloader_get_qualities))
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtractedVideoCard(
  state: ExtractionUiState.Loaded,
  onSelectOption: (VideoFormatOption) -> Unit,
  onDownloadClick: () -> Unit,
) {
  val info = state.info
  val selected = state.selectedOption

  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(24.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(
          modifier = Modifier
            .size(width = 120.dp, height = 72.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
          contentAlignment = Alignment.Center,
        ) {
          val bmp = state.thumbnailBitmap
          if (bmp != null) {
            Image(
              bitmap = remember(bmp) { bmp.asImageBitmap() },
              contentDescription = info.title,
              contentScale = ContentScale.Crop,
              modifier = Modifier.fillMaxSize(),
            )
          } else {
            Icon(
              Icons.Filled.VideoFile,
              contentDescription = null,
              modifier = Modifier.size(32.dp),
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          if (info.durationSeconds > 0L) {
            Surface(
              shape = RoundedCornerShape(6.dp),
              color = Color.Black.copy(alpha = 0.72f),
              modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(4.dp),
            ) {
              Text(
                text = formatDuration(info.durationSeconds),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
              )
            }
          }
        }

        Column(
          modifier = Modifier.weight(1f),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Text(
            text = info.title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = info.channel,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      Text(
        text = stringResource(R.string.downloader_available_qualities),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
      )

      FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        info.formats.forEachIndexed { index, option ->
          val isSelected = option.itag == selected.itag && option.label == selected.label
          val sizeText = option.contentLengthBytes?.let { " · ${formatBytes(it)}" } ?: ""
          FilterChip(
            selected = isSelected,
            onClick = { onSelectOption(option) },
            modifier = Modifier.testTag("downloader_quality_chip_$index"),
            leadingIcon = {
              Icon(
                imageVector = if (option.isAudioOnly) Icons.Filled.AudioFile else Icons.Filled.Hd,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
            },
            label = {
              Text(
                text = "${option.label}$sizeText",
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
              )
            },
            colors = FilterChipDefaults.filterChipColors(
              selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
              selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
              selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
          )
        }
      }

      Text(
        text = "${selected.subLabel}${selected.contentLengthBytes?.let { " · Approx. ${formatBytes(it)}" } ?: ""}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      Button(
        onClick = onDownloadClick,
        modifier = Modifier
          .fillMaxWidth()
          .height(50.dp)
          .testTag("downloader_start_download_button"),
        shape = RoundedCornerShape(16.dp),
      ) {
        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text(
          text = stringResource(R.string.downloader_download_button, selected.label),
          fontWeight = FontWeight.Bold,
        )
      }
    }
  }
}

@Composable
private fun DownloadTaskCard(
  task: DownloadTask,
  onPlayClick: () -> Unit,
  onCancelClick: () -> Unit,
  onRetryClick: () -> Unit,
  onDeleteClick: () -> Unit,
) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .then(
        if (task.status == DownloadStatus.COMPLETED && !task.outputUri.isNullOrBlank()) {
          Modifier.clickable(onClick = onPlayClick)
        } else {
          Modifier
        }
      )
      .testTag("download_task_card_${task.id}"),
    shape = RoundedCornerShape(20.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = when (task.status) {
            DownloadStatus.COMPLETED -> Icons.Filled.CheckCircle
            DownloadStatus.FAILED, DownloadStatus.CANCELLED -> Icons.Filled.ErrorOutline
            else -> if (task.isAudioOnly) Icons.Filled.AudioFile else Icons.Filled.Download
          },
          contentDescription = null,
          tint = when (task.status) {
            DownloadStatus.COMPLETED -> MaterialTheme.colorScheme.primary
            DownloadStatus.FAILED -> MaterialTheme.colorScheme.error
            DownloadStatus.CANCELLED -> MaterialTheme.colorScheme.outline
            else -> MaterialTheme.colorScheme.primary
          },
          modifier = Modifier.size(24.dp),
        )

        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = task.title,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = "${task.qualityLabel} · ${statusSubtitle(task)}",
            style = MaterialTheme.typography.bodySmall,
            color = if (task.status == DownloadStatus.FAILED) {
              MaterialTheme.colorScheme.error
            } else {
              MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }

        when (task.status) {
          DownloadStatus.QUEUED, DownloadStatus.DOWNLOADING, DownloadStatus.MUXING -> {
            IconButton(
              onClick = onCancelClick,
              modifier = Modifier.testTag("download_cancel_${task.id}"),
            ) {
              Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.generic_cancel))
            }
          }
          DownloadStatus.COMPLETED -> {
            FilledTonalButton(
              onClick = onPlayClick,
              modifier = Modifier.testTag("download_play_${task.id}"),
              contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
              Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(4.dp))
              Text(stringResource(R.string.play))
            }
            IconButton(
              onClick = onDeleteClick,
              modifier = Modifier.testTag("download_delete_${task.id}"),
            ) {
              Icon(Icons.Filled.DeleteOutline, contentDescription = stringResource(R.string.delete))
            }
          }
          DownloadStatus.FAILED, DownloadStatus.CANCELLED -> {
            IconButton(
              onClick = onRetryClick,
              modifier = Modifier.testTag("download_retry_${task.id}"),
            ) {
              Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.generic_retry))
            }
            IconButton(
              onClick = onDeleteClick,
              modifier = Modifier.testTag("download_delete_${task.id}"),
            ) {
              Icon(Icons.Filled.DeleteOutline, contentDescription = stringResource(R.string.delete))
            }
          }
        }
      }

      AnimatedVisibility(
        visible = task.status == DownloadStatus.DOWNLOADING || task.status == DownloadStatus.QUEUED || task.status == DownloadStatus.MUXING
      ) {
        if (task.status == DownloadStatus.MUXING || task.totalBytes <= 0L) {
          LinearProgressIndicator(
            modifier = Modifier
              .fillMaxWidth()
              .height(6.dp)
              .clip(RoundedCornerShape(3.dp)),
          )
        } else {
          LinearProgressIndicator(
            progress = { task.progressFraction },
            modifier = Modifier
              .fillMaxWidth()
              .height(6.dp)
              .clip(RoundedCornerShape(3.dp)),
          )
        }
      }
    }
  }
}

@Composable
private fun DownloaderHintCard() {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(18.dp),
    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Text(
        text = stringResource(R.string.downloader_hint_title),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
      )
      Text(
        text = stringResource(R.string.downloader_hint_body),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
      )
    }
  }
}

private fun statusSubtitle(task: DownloadTask): String =
  when (task.status) {
    DownloadStatus.QUEUED -> "Queued for background download..."
    DownloadStatus.DOWNLOADING -> {
      val downloaded = formatBytes(task.downloadedBytes)
      val total = if (task.totalBytes > 0L) " / ${formatBytes(task.totalBytes)}" else ""
      val pct = if (task.totalBytes > 0L) " (${(task.progressFraction * 100).toInt()}%)" else ""
      val speed = if (task.speedBytesPerSec > 0L) " · ${formatBytes(task.speedBytesPerSec)}/s" else ""
      "$downloaded$total$pct$speed"
    }
    DownloadStatus.MUXING -> "Merging HD video & audio..."
    DownloadStatus.COMPLETED -> "Saved to Downloads/REX Player · ${formatBytes(task.totalBytes)}"
    DownloadStatus.FAILED -> task.errorMessage ?: "Download failed"
    DownloadStatus.CANCELLED -> "Cancelled"
  }

private fun formatBytes(bytes: Long): String {
  if (bytes <= 0L) return "0 B"
  val kb = bytes / 1024.0
  val mb = kb / 1024.0
  val gb = mb / 1024.0
  return when {
    gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
    mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
    kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
    else -> "$bytes B"
  }
}

private fun formatDuration(totalSeconds: Long): String {
  val hours = totalSeconds / 3600
  val minutes = (totalSeconds % 3600) / 60
  val seconds = totalSeconds % 60
  return if (hours > 0) {
    String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
  } else {
    String.format(Locale.US, "%d:%02d", minutes, seconds)
  }
}
