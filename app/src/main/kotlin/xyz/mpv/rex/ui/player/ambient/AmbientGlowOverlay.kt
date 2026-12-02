package xyz.mpv.rex.ui.player.ambient

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import kotlin.math.pow
import xyz.mpv.rex.ui.player.PlayerViewModel
import xyz.mpv.rex.ui.player.VideoAspect

@Composable
fun AmbientGlowOverlay(
  viewModel: PlayerViewModel,
  modifier: Modifier = Modifier
) {
  val isEnabled by viewModel.ambientController.isAmbientEnabled.collectAsState()
  if (!isEnabled) return

  val aspectMode by viewModel.videoAspect.collectAsState()
  val customAspect by viewModel.currentAspectRatio.collectAsState()
  if (aspectMode != VideoAspect.Fit && customAspect <= 0.0) return

  val zoom by viewModel.videoZoom.collectAsState()
  val panX by viewModel.videoPanX.collectAsState()
  val panY by viewModel.videoPanY.collectAsState()
  val advancedZoom by viewModel.advancedZoomEnabled.collectAsState()
  val scaleXState by viewModel.videoScaleX.collectAsState()
  val scaleYState by viewModel.videoScaleY.collectAsState()
  val ambientColors by viewModel.ambientController.ambientColors.collectAsState()

  val animLeft by animateColorAsState(
    targetValue = ambientColors.left,
    animationSpec = tween(360),
    label = "ambient_left"
  )
  val animRight by animateColorAsState(
    targetValue = ambientColors.right,
    animationSpec = tween(360),
    label = "ambient_right"
  )
  val animTop by animateColorAsState(
    targetValue = ambientColors.top,
    animationSpec = tween(360),
    label = "ambient_top"
  )
  val animBottom by animateColorAsState(
    targetValue = ambientColors.bottom,
    animationSpec = tween(360),
    label = "ambient_bottom"
  )

  BoxWithConstraints(modifier = modifier.fillMaxSize()) {
    val screenW = constraints.maxWidth.toFloat()
    val screenH = constraints.maxHeight.toFloat()
    if (screenW <= 0f || screenH <= 0f) return@BoxWithConstraints

    val rawVideoAspect = if (customAspect > 0.0) {
      customAspect
    } else {
      viewModel.getVideoOutAspect() ?: (16.0 / 9.0)
    }
    val videoAspect = rawVideoAspect.toFloat().coerceAtLeast(0.01f)
    val screenAspect = screenW / screenH
    val baseW = if (screenAspect > videoAspect) screenH * videoAspect else screenW
    val baseH = if (screenAspect > videoAspect) screenH else screenW / videoAspect

    val (scaleX, scaleY) = if (advancedZoom) {
      scaleXState.coerceAtLeast(0.01f) to scaleYState.coerceAtLeast(0.01f)
    } else {
      val scale = 2f.pow(zoom).coerceAtLeast(0.01f)
      scale to scale
    }

    val renderedW = baseW * scaleX
    val renderedH = baseH * scaleY
    val centerX = screenW / 2f + panX * renderedW
    val centerY = screenH / 2f + panY * renderedH
    val videoLeft = centerX - renderedW / 2f
    val videoRight = centerX + renderedW / 2f
    val videoTop = centerY - renderedH / 2f
    val videoBottom = centerY + renderedH / 2f

    // The overlay is strictly confined to the unused screen margins.
    // No feather, tint, or glow is drawn over even one video pixel.
    val leftMargin = videoLeft.coerceIn(0f, screenW)
    val rightMarginStart = videoRight.coerceIn(0f, screenW)
    val topMargin = videoTop.coerceIn(0f, screenH)
    val bottomMarginStart = videoBottom.coerceIn(0f, screenH)

    val alphaFactor = if (zoom < 0f) {
      ((zoom + 0.2f) / 0.2f).coerceIn(0f, 1f)
    } else {
      1f
    }
    if (alphaFactor <= 0.01f) return@BoxWithConstraints

    val glowAlpha = 0.74f * alphaFactor

    Canvas(modifier = Modifier.fillMaxSize()) {
      if (leftMargin > 1f && animLeft != Color.Transparent) {
        val glow = animLeft.copy(alpha = glowAlpha)
        drawRect(
          brush = Brush.horizontalGradient(
            colorStops = arrayOf(
              0f to glow.copy(alpha = 0f),
              0.68f to glow,
              1f to glow.copy(alpha = 0f)
            ),
            startX = 0f,
            endX = leftMargin
          ),
          topLeft = Offset(0f, 0f),
          size = Size(leftMargin, screenH)
        )
      }

      if (rightMarginStart < screenW - 1f && animRight != Color.Transparent) {
        val glow = animRight.copy(alpha = glowAlpha)
        drawRect(
          brush = Brush.horizontalGradient(
            colorStops = arrayOf(
              0f to glow.copy(alpha = 0f),
              0.32f to glow,
              1f to glow.copy(alpha = 0f)
            ),
            startX = rightMarginStart,
            endX = screenW
          ),
          topLeft = Offset(rightMarginStart, 0f),
          size = Size(screenW - rightMarginStart, screenH)
        )
      }

      // Full-width top/bottom bands also softly blend the four outside corners.
      if (topMargin > 1f && animTop != Color.Transparent) {
        val glow = animTop.copy(alpha = glowAlpha)
        drawRect(
          brush = Brush.verticalGradient(
            colorStops = arrayOf(
              0f to glow.copy(alpha = 0f),
              0.68f to glow,
              1f to glow.copy(alpha = 0f)
            ),
            startY = 0f,
            endY = topMargin
          ),
          topLeft = Offset(0f, 0f),
          size = Size(screenW, topMargin)
        )
      }

      if (bottomMarginStart < screenH - 1f && animBottom != Color.Transparent) {
        val glow = animBottom.copy(alpha = glowAlpha)
        drawRect(
          brush = Brush.verticalGradient(
            colorStops = arrayOf(
              0f to glow.copy(alpha = 0f),
              0.32f to glow,
              1f to glow.copy(alpha = 0f)
            ),
            startY = bottomMarginStart,
            endY = screenH
          ),
          topLeft = Offset(0f, bottomMarginStart),
          size = Size(screenW, screenH - bottomMarginStart)
        )
      }
    }
  }
}
