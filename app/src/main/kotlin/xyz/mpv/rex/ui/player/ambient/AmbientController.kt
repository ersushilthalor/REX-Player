package xyz.mpv.rex.ui.player.ambient

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import xyz.mpv.rex.preferences.PlayerPreferences
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Samples the actual picture edges and drives ambient light drawn only in the
 * letterbox/pillarbox area. The video surface itself is never modified.
 */
class AmbientController(
  private val playerPreferences: PlayerPreferences,
  private val scope: CoroutineScope,
  private val onShowText: (Boolean) -> Unit
) {
  companion object {
    private const val CAPTURE_INTERVAL_MS = 250L
    private const val BITMAP_WIDTH = 48
    private const val BITMAP_HEIGHT = 27
  }

  private val _isAmbientEnabled = MutableStateFlow(playerPreferences.isAmbientEnabled.get())
  val isAmbientEnabled: StateFlow<Boolean> = _isAmbientEnabled.asStateFlow()

  private val _ambientColors = MutableStateFlow(AmbientColors())
  val ambientColors: StateFlow<AmbientColors> = _ambientColors.asStateFlow()

  private val captureBitmap =
    Bitmap.createBitmap(BITMAP_WIDTH, BITMAP_HEIGHT, Bitmap.Config.ARGB_8888)
  private val handler = Handler(Looper.getMainLooper())
  private var captureJob: Job? = null
  private var capturePending = false
  private var captureGeneration = 0

  fun toggleAmbientMode() {
    val newState = !_isAmbientEnabled.value
    _isAmbientEnabled.value = newState
    playerPreferences.isAmbientEnabled.set(newState)
    if (!newState) _ambientColors.value = AmbientColors()
    onShowText(newState)
  }

  fun startCapture(
    surfaceViewProvider: () -> SurfaceView?,
    isPlayingProvider: () -> Boolean,
    isEligibleProvider: () -> Boolean,
    videoAspectProvider: () -> Double?
  ) {
    captureJob?.cancel()
    val generation = ++captureGeneration
    capturePending = false

    captureJob = scope.launch {
      while (isActive) {
        delay(CAPTURE_INTERVAL_MS)
        if (!_isAmbientEnabled.value ||
          !isEligibleProvider() ||
          !isPlayingProvider() ||
          capturePending
        ) continue

        val surfaceView = surfaceViewProvider() ?: continue
        if (!surfaceView.holder.surface.isValid) continue

        capturePending = true
        try {
          PixelCopy.request(
            surfaceView,
            captureBitmap,
            { copyResult ->
              if (generation == captureGeneration) {
                capturePending = false
                if (copyResult == PixelCopy.SUCCESS &&
                  _isAmbientEnabled.value &&
                  isEligibleProvider() &&
                  isPlayingProvider()
                ) {
                  processBitmapColors(captureBitmap, videoAspectProvider())
                }
              }
            },
            handler
          )
        } catch (_: Exception) {
          if (generation == captureGeneration) capturePending = false
        }
      }
    }
  }

  fun stopCapture() {
    captureGeneration++
    capturePending = false
    captureJob?.cancel()
    captureJob = null
    _ambientColors.value = AmbientColors()
  }

  /**
   * Finds the fitted picture rectangle inside the captured SurfaceView and
   * samples narrow bands along its four real edges, not broad image quadrants.
   */
  private fun processBitmapColors(bitmap: Bitmap, videoAspect: Double?) {
    val width = bitmap.width
    val height = bitmap.height
    if (width <= 0 || height <= 0) return

    val canvasAspect = width.toFloat() / height.toFloat()
    val aspect = videoAspect
      ?.takeIf { it.isFinite() && it > 0.0 }
      ?.toFloat()
      ?: canvasAspect

    var contentLeft = 0
    var contentTop = 0
    var contentWidth = width
    var contentHeight = height

    if (aspect < canvasAspect) {
      contentWidth = (height * aspect).roundToInt().coerceIn(1, width)
      contentLeft = (width - contentWidth) / 2
    } else if (aspect > canvasAspect) {
      contentHeight = (width / aspect).roundToInt().coerceIn(1, height)
      contentTop = (height - contentHeight) / 2
    }

    val contentRight = contentLeft + contentWidth
    val contentBottom = contentTop + contentHeight
    val verticalBand = max(1, (contentWidth * 0.16f).roundToInt()).coerceAtMost(contentWidth)
    val horizontalBand = max(1, (contentHeight * 0.18f).roundToInt()).coerceAtMost(contentHeight)
    val horizontalInset = minOf(
      (contentWidth * 0.08f).roundToInt(),
      (contentWidth - 1).coerceAtLeast(0) / 2
    )
    val verticalInset = minOf(
      (contentHeight * 0.08f).roundToInt(),
      (contentHeight - 1).coerceAtLeast(0) / 2
    )

    val pixels = IntArray(width * height)
    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

    val leftColor = averageColor(
      pixels, width, height,
      contentLeft, contentLeft + verticalBand,
      contentTop + verticalInset, contentBottom - verticalInset
    )
    val rightColor = averageColor(
      pixels, width, height,
      contentRight - verticalBand, contentRight,
      contentTop + verticalInset, contentBottom - verticalInset
    )
    val topColor = averageColor(
      pixels, width, height,
      contentLeft + horizontalInset, contentRight - horizontalInset,
      contentTop, contentTop + horizontalBand
    )
    val bottomColor = averageColor(
      pixels, width, height,
      contentLeft + horizontalInset, contentRight - horizontalInset,
      contentBottom - horizontalBand, contentBottom
    )

    _ambientColors.value = AmbientColors(
      left = leftColor,
      right = rightColor,
      top = topColor,
      bottom = bottomColor
    )
  }

  /** Average in linear-light space for more faithful edge-colour sampling. */
  private fun averageColor(
    pixels: IntArray,
    bitmapWidth: Int,
    bitmapHeight: Int,
    startX: Int,
    endX: Int,
    startY: Int,
    endY: Int
  ): Color {
    if (bitmapWidth <= 0 || bitmapHeight <= 0) return Color.Transparent

    val safeStartX = startX.coerceIn(0, bitmapWidth - 1)
    val safeEndX = endX.coerceIn(safeStartX + 1, bitmapWidth)
    val safeStartY = startY.coerceIn(0, bitmapHeight - 1)
    val safeEndY = endY.coerceIn(safeStartY + 1, bitmapHeight)

    var totalRed = 0.0
    var totalGreen = 0.0
    var totalBlue = 0.0
    var count = 0

    for (y in safeStartY until safeEndY) {
      for (x in safeStartX until safeEndX) {
        val pixel = pixels[y * bitmapWidth + x]
        if (android.graphics.Color.alpha(pixel) < 16) continue

        totalRed += srgbToLinear(android.graphics.Color.red(pixel) / 255.0)
        totalGreen += srgbToLinear(android.graphics.Color.green(pixel) / 255.0)
        totalBlue += srgbToLinear(android.graphics.Color.blue(pixel) / 255.0)
        count++
      }
    }

    if (count == 0) return Color.Transparent

    val red = linearToSrgb(totalRed / count)
    val green = linearToSrgb(totalGreen / count)
    val blue = linearToSrgb(totalBlue / count)
    if (maxOf(red, green, blue) < 0.035) return Color.Transparent

    val colorInt = android.graphics.Color.rgb(
      (red * 255.0).roundToInt().coerceIn(0, 255),
      (green * 255.0).roundToInt().coerceIn(0, 255),
      (blue * 255.0).roundToInt().coerceIn(0, 255)
    )
    return boostColor(colorInt)
  }

  private fun srgbToLinear(value: Double): Double =
    if (value <= 0.04045) value / 12.92
    else Math.pow((value + 0.055) / 1.055, 2.4)

  private fun linearToSrgb(value: Double): Double {
    val safe = value.coerceIn(0.0, 1.0)
    return if (safe <= 0.0031308) safe * 12.92
    else 1.055 * Math.pow(safe, 1.0 / 2.4) - 0.055
  }

  /** Lift luminance while preserving neutral whites and the source hue. */
  private fun boostColor(colorInt: Int): Color {
    val hsv = FloatArray(3)
    android.graphics.Color.RGBToHSV(
      android.graphics.Color.red(colorInt),
      android.graphics.Color.green(colorInt),
      android.graphics.Color.blue(colorInt),
      hsv
    )
    hsv[1] = (hsv[1] * 1.16f).coerceIn(0f, 0.96f)
    hsv[2] = (hsv[2] * 1.28f + 0.035f).coerceAtMost(0.95f)
    return Color(android.graphics.Color.HSVToColor(hsv))
  }

  fun cleanup() {
    stopCapture()
  }
}
