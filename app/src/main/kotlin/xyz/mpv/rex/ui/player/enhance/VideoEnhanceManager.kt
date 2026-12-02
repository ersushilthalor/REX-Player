package xyz.mpv.rex.ui.player.enhance

import androidx.annotation.StringRes
import `is`.xyz.mpv.MPVLib
import xyz.mpv.rex.R
import xyz.mpv.rex.preferences.DecoderPreferences
import xyz.mpv.rex.ui.player.Debanding
import xyz.mpv.rex.ui.player.VideoFilters
import kotlin.math.roundToInt

enum class VideoEnhancePreset(
  @StringRes val titleRes: Int,
  @StringRes val descRes: Int,
  val baseBrightness: Int,
  val baseContrast: Int,
  val baseSaturation: Int,
  val baseGamma: Int,
  val baseSharpness: Float,
  val preferDeband: Boolean,
) {
  HD_CLARITY(
    titleRes = R.string.enhance_preset_clarity,
    descRes = R.string.enhance_preset_clarity_desc,
    baseBrightness = 3,
    baseContrast = 14,
    baseSaturation = 12,
    baseGamma = 4,
    baseSharpness = 0.85f,
    preferDeband = true,
  ),
  VIVID_POP(
    titleRes = R.string.enhance_preset_vivid,
    descRes = R.string.enhance_preset_vivid_desc,
    baseBrightness = 5,
    baseContrast = 18,
    baseSaturation = 28,
    baseGamma = 2,
    baseSharpness = 0.7f,
    preferDeband = false,
  ),
  CINEMA_HDR(
    titleRes = R.string.enhance_preset_cinema,
    descRes = R.string.enhance_preset_cinema_desc,
    baseBrightness = -2,
    baseContrast = 22,
    baseSaturation = 10,
    baseGamma = -4,
    baseSharpness = 0.5f,
    preferDeband = true,
  ),
  LOW_LIGHT_BOOST(
    titleRes = R.string.enhance_preset_low_light,
    descRes = R.string.enhance_preset_low_light_desc,
    baseBrightness = 14,
    baseContrast = 10,
    baseSaturation = 8,
    baseGamma = 18,
    baseSharpness = 0.45f,
    preferDeband = true,
  ),
  ANIME_CRISP(
    titleRes = R.string.enhance_preset_anime,
    descRes = R.string.enhance_preset_anime_desc,
    baseBrightness = 4,
    baseContrast = 12,
    baseSaturation = 20,
    baseGamma = 3,
    baseSharpness = 1.05f,
    preferDeband = true,
  );

  companion object {
    fun fromName(name: String): VideoEnhancePreset =
      entries.firstOrNull { it.name == name } ?: HD_CLARITY
  }
}

object VideoEnhanceManager {
  fun applyLive(
    prefs: DecoderPreferences,
    bypassForCompare: Boolean = false,
  ) {
    val enabled = prefs.enhanceEnabled.get() && !bypassForCompare

    if (!enabled) {
      // Restore manual VideoFilters & Debanding values cleanly
      VideoFilters.entries.forEach { filter ->
        val baseline = filter.preference(prefs).get()
        if (filter == VideoFilters.SHARPNESS) {
          runCatching { MPVLib.setPropertyFloat("sharpen", baseline.toFloat()) }
        } else {
          runCatching { MPVLib.setPropertyInt(filter.mpvProperty, baseline) }
        }
      }
      when (prefs.debanding.get()) {
        Debanding.None -> {
          runCatching { MPVLib.setPropertyString("deband", "no") }
        }
        Debanding.CPU -> {
          runCatching { MPVLib.setPropertyString("deband", "no") }
        }
        Debanding.GPU -> {
          runCatching { MPVLib.setPropertyString("deband", "yes") }
        }
      }
      runCatching { MPVLib.setPropertyString("scale", "bilinear") }
      return
    }

    val preset = VideoEnhancePreset.fromName(prefs.enhancePreset.get())
    val strengthFactor = (prefs.enhanceStrength.get().coerceIn(0, 100)) / 100f
    val crispFactor = (prefs.enhanceSharpness.get().coerceIn(0, 100)) / 100f
    val useDenoiseDeband = prefs.enhanceDenoise.get() && preset.preferDeband

    val targetBrightness = (prefs.brightnessFilter.get() + preset.baseBrightness * strengthFactor)
      .roundToInt().coerceIn(-100, 100)
    val targetContrast = (prefs.contrastFilter.get() + preset.baseContrast * strengthFactor)
      .roundToInt().coerceIn(-100, 100)
    val targetSaturation = (prefs.saturationFilter.get() + preset.baseSaturation * strengthFactor)
      .roundToInt().coerceIn(-100, 100)
    val targetGamma = (prefs.gammaFilter.get() + preset.baseGamma * strengthFactor)
      .roundToInt().coerceIn(-100, 100)
    val targetHue = prefs.hueFilter.get().coerceIn(-100, 100)
    val targetSharpen = (prefs.sharpnessFilter.get().toFloat() + preset.baseSharpness * (0.4f + 1.1f * crispFactor))
      .coerceIn(-5f, 5f)

    runCatching { MPVLib.setPropertyInt("brightness", targetBrightness) }
    runCatching { MPVLib.setPropertyInt("contrast", targetContrast) }
    runCatching { MPVLib.setPropertyInt("saturation", targetSaturation) }
    runCatching { MPVLib.setPropertyInt("gamma", targetGamma) }
    runCatching { MPVLib.setPropertyInt("hue", targetHue) }
    runCatching { MPVLib.setPropertyFloat("sharpen", targetSharpen) }

    // GPU-accelerated upscaling and debanding when enhancement is active
    runCatching {
      MPVLib.setPropertyString("scale", if (strengthFactor >= 0.45f) "mitchell" else "bilinear")
    }
    runCatching {
      val debandOn = useDenoiseDeband || prefs.debanding.get() == Debanding.GPU
      MPVLib.setPropertyString("deband", if (debandOn) "yes" else "no")
    }
  }
}
