package io.github.realkhfan.foco.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.weight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.realkhfan.foco.settings.AppSettings
import io.github.realkhfan.foco.settings.VideoFilterPreset
import kotlin.math.roundToInt

private val EditorYellow = Color(0xFFFFD34F)
private val EditorPanel = Color(0xF0252428)

private enum class VideoEditControl(
    val title: String,
    val basic: Boolean,
    val min: Float = -1f,
    val max: Float = 1f,
) {
    TONALITY("Tonality", true),
    SATURATION("Saturation", true),
    CONTRAST("Contrast", true),
    EXPOSURE("Exposure", true, -2f, 2f),
    TEMPERATURE("Temp", false),
    TINT("Tint", false),
    HIGHLIGHTS("Highlights", false),
    SHADOWS("Shadows", false),
    BRIGHTNESS("Video Brightness", false),
    GRAIN("Grain", false, 0f, 1f),
    CLARITY("Clarity", false, 0f, 1f),
    SHARPNESS("Sharpness", false, 0f, 1f);

    fun value(settings: AppSettings): Float = when (this) {
        TONALITY -> settings.videoTonality
        SATURATION -> settings.videoSaturation
        CONTRAST -> settings.videoContrast
        EXPOSURE -> settings.videoExposure
        TEMPERATURE -> settings.videoTemperature
        TINT -> settings.videoTint
        HIGHLIGHTS -> settings.videoHighlights
        SHADOWS -> settings.videoShadows
        BRIGHTNESS -> settings.videoBrightness
        GRAIN -> settings.videoGrain
        CLARITY -> settings.videoClarity
        SHARPNESS -> settings.videoSharpnessAmount
    }

    fun update(settings: AppSettings, value: Float) {
        val v = value.coerceIn(min, max)
        when (this) {
            TONALITY -> settings.videoTonality = v
            SATURATION -> settings.videoSaturation = v
            CONTRAST -> settings.videoContrast = v
            EXPOSURE -> settings.videoExposure = v
            TEMPERATURE -> settings.videoTemperature = v
            TINT -> settings.videoTint = v
            HIGHLIGHTS -> settings.videoHighlights = v
            SHADOWS -> settings.videoShadows = v
            BRIGHTNESS -> settings.videoBrightness = v
            GRAIN -> settings.videoGrain = v
            CLARITY -> settings.videoClarity = v
            SHARPNESS -> settings.videoSharpnessAmount = v
        }
    }

    fun formatted(settings: AppSettings): String {
        val v = value(settings)
        return if (this == EXPOSURE) "%.1f".format(v) else (v * 100f).roundToInt().toString()
    }
}

/**
 * Camera-Pro-style video colour editor. Values update the shared GPU effect immediately, so
 * both the CameraX preview and the encoded video receive the same grade.
 */
@Composable
internal fun VideoEditPanel(
    state: AppState,
    settings: AppSettings,
    actions: CameraActions,
    modifier: Modifier = Modifier,
) {
    var advanced by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(VideoEditControl.EXPOSURE) }
    val visibleControls = VideoEditControl.entries.filter { it.basic != advanced }
    val control = if (selected in visibleControls) selected else visibleControls.first()
    val scrollState = rememberScrollState()

    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp))
            .background(EditorPanel)
            .border(1.dp, Color.White.copy(alpha = 0.19f), RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp))
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.align(Alignment.CenterHorizontally).size(width = 38.dp, height = 4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.24f)))

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .clip(CircleShape)
                    .background(Color(0x553D3B40))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                EditorTab("Basic", selected = !advanced, onClick = {
                    advanced = false
                    if (!selected.basic) selected = VideoEditControl.EXPOSURE
                })
                EditorTab("Advanced", selected = advanced, onClick = {
                    advanced = true
                    if (selected.basic) selected = VideoEditControl.TEMPERATURE
                })
            }
            Row(
                Modifier
                    .clip(CircleShape)
                    .background(Color(0x553D3B40))
                    .clickable {
                        settings.videoFilter = VideoFilterPreset.ORIGINAL
                        VideoEditControl.entries.forEach { it.update(settings, 0f) }
                        selected = VideoEditControl.EXPOSURE
                        actions.videoLookChanged()
                        actions.haptic()
                    }
                    .padding(horizontal = 15.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.AutoMirrored.Rounded.Refresh, null, tint = EditorYellow, modifier = Modifier.size(18.dp))
                Text("Reset", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VideoFilterPreset.entries.forEach { preset ->
                val active = settings.videoFilter == preset
                Box(
                    Modifier
                        .clip(CircleShape)
                        .background(if (active) Color(0xFF514A3A) else Color(0x55474449))
                        .border(if (active) 1.dp else 0.dp, if (active) EditorYellow.copy(alpha = 0.8f) else Color.Transparent, CircleShape)
                        .clickable {
                            settings.videoFilter = preset
                            actions.videoLookChanged()
                            actions.haptic()
                        }
                        .padding(horizontal = 13.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        preset.title,
                        color = if (active) EditorYellow else Color.White.copy(alpha = 0.84f),
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }

        visibleControls.chunked(4).forEach { rowControls ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                rowControls.forEach { item ->
                    val active = item == control
                    Column(
                        Modifier
                            .weight(1f)
                            .height(70.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(if (active) Color(0x444A454E) else Color(0x222F2D32))
                            .border(
                                if (active) 1.dp else 0.7.dp,
                                if (active) Color.White.copy(alpha = 0.34f) else Color.White.copy(alpha = 0.09f),
                                RoundedCornerShape(20.dp),
                            )
                            .clickable {
                                selected = item
                                actions.haptic()
                            }
                            .padding(horizontal = 4.dp, vertical = 7.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            item.formatted(settings),
                            color = if (active) EditorYellow else Color.White,
                            fontSize = 21.sp,
                            lineHeight = 24.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            item.title,
                            color = if (active) EditorYellow.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.55f),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                repeat(4 - rowControls.size) { Spacer(Modifier.weight(1f)) }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(25.dp))
                .background(Color(0x4D09090B))
                .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(25.dp))
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(EditorYellow))
                Text(
                    control.title,
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
                Text(
                    control.formatted(settings),
                    color = EditorYellow,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Slider(
                value = control.value(settings),
                onValueChange = { value ->
                    control.update(settings, value)
                    actions.videoLookChanged()
                },
                valueRange = control.min..control.max,
                colors = SliderDefaults.colors(
                    thumbColor = EditorYellow,
                    activeTrackColor = EditorYellow,
                    inactiveTrackColor = Color.White.copy(alpha = 0.22f),
                    activeTickColor = Color.Transparent,
                    inactiveTickColor = Color.Transparent,
                ),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (control.min < 0f) control.min.toString() else "0", color = Color.White.copy(alpha = 0.43f), fontSize = 10.sp)
                Text("Drag to adjust", color = Color.White.copy(alpha = 0.43f), fontSize = 10.sp)
                Text(control.max.toString(), color = Color.White.copy(alpha = 0.43f), fontSize = 10.sp)
            }
        }
    }
}

@Composable
private fun EditorTab(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(CircleShape)
            .background(if (selected) Color(0xFF6D6866) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 17.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (selected) Color.White else Color.White.copy(alpha = 0.56f), fontWeight = FontWeight.Bold, fontSize = 14.sp)
    }
}
