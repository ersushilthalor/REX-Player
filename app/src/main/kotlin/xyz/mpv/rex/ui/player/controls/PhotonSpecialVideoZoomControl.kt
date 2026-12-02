package xyz.mpv.rex.ui.player.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import xyz.mpv.rex.ui.player.PhotonVideoLens

@Composable
internal fun PhotonSpecialVideoZoomControl(
  zoomRatio: Float,
  activeLens: PhotonVideoLens,
  hasUltraWide: Boolean,
  onZoomChange: (Float) -> Unit,
  modifier: Modifier = Modifier,
) {
  val minimum = if (hasUltraWide) 0.5f else 1f
  val currentZoom = zoomRatio.coerceIn(minimum, 3.5f)
  val lensLabel = when (activeLens) {
    PhotonVideoLens.ULTRA_WIDE -> "ULTRA-WIDE"
    PhotonVideoLens.TELEPHOTO -> "TELEPHOTO"
    PhotonVideoLens.MAIN -> "MAIN CAMERA"
  }

  Surface(
    modifier = modifier,
    color = Color.Black.copy(alpha = 0.62f),
    contentColor = Color.White,
    shape = RoundedCornerShape(18.dp),
    tonalElevation = 0.dp,
    shadowElevation = 6.dp,
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 14.dp, vertical = 9.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = "SPECIAL VIDEO · $lensLabel",
          style = MaterialTheme.typography.labelSmall,
          color = Color.White.copy(alpha = 0.82f),
          fontWeight = FontWeight.SemiBold,
          maxLines = 1,
        )
        Text(
          text = String.format(java.util.Locale.US, "%.2f×", currentZoom),
          style = MaterialTheme.typography.titleSmall,
          color = Color.White,
          fontWeight = FontWeight.Bold,
        )
      }

      Slider(
        value = currentZoom,
        onValueChange = onZoomChange,
        valueRange = minimum..3.5f,
        modifier = Modifier
          .fillMaxWidth()
          .height(30.dp),
        colors = SliderDefaults.colors(
          thumbColor = Color.White,
          activeTrackColor = Color.White,
          inactiveTrackColor = Color.White.copy(alpha = 0.28f),
          activeTickColor = Color.Transparent,
          inactiveTickColor = Color.Transparent,
        ),
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        val presets = buildList {
          if (hasUltraWide) add(0.5f)
          addAll(listOf(1f, 2f, 3.5f))
        }
        presets.forEach { preset ->
          val selected = kotlin.math.abs(currentZoom - preset) <= 0.035f
          val label = when (preset) {
            0.5f -> "0.5×"
            3.5f -> "3.5×"
            else -> "${preset.toInt()}×"
          }
          Box(
            modifier = Modifier
              .clip(CircleShape)
              .background(if (selected) Color.White.copy(alpha = 0.18f) else Color.Transparent)
              .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
              ) { onZoomChange(preset) }
              .padding(horizontal = 13.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              text = label,
              color = if (selected) Color.White else Color.White.copy(alpha = 0.72f),
              fontSize = 13.sp,
              fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            )
          }
        }
      }
    }
  }
}
