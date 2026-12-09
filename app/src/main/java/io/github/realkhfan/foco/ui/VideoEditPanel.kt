package io.github.realkhfan.foco.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.realkhfan.foco.settings.AppSettings
import io.github.realkhfan.foco.settings.VideoFilterPreset
import java.util.Locale
import kotlin.math.roundToInt

private val EditorYellow = Color(0xFFFFD34F)
private val EditorPanel = Color(0xF0252428)
private val EditorTile = Color(0x242F2D32)

private enum class VideoEditControl(
    val title: String,
    val min: Float = -1f,
    val max: Float = 1f,
) {
    TONALITY("Tonality"),
    SATURATION("Saturation"),
    CONTRAST("Contrast"),
    EXPOSURE("Exposure", -2f, 2f),
    TEMPERATURE("Temp"),
    TINT("Tint"),
    HIGHLIGHTS("Highlights"),
    SHADOWS("Shadows"),
    BRIGHTNESS("Video Brightness"),
    GRAIN("Grain", 0f, 1f),
    CLARITY("Clarity", 0f, 1f),
    SHARPNESS("Sharpness", 0f, 1f);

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
        val safe = value.takeIf { it.isFinite() }?.coerceIn(min, max) ?: 0f
        when (this) {
            TONALITY -> settings.videoTonality = safe
            SATURATION -> settings.videoSaturation = safe
            CONTRAST -> settings.videoContrast = safe
            EXPOSURE -> settings.videoExposure = safe
            TEMPERATURE -> settings.videoTemperature = safe
            TINT -> settings.videoTint = safe
            HIGHLIGHTS -> settings.videoHighlights = safe
            SHADOWS -> settings.videoShadows = safe
            BRIGHTNESS -> settings.videoBrightness = safe
            GRAIN -> settings.videoGrain = safe
            CLARITY -> settings.videoClarity = safe
            SHARPNESS -> settings.videoSharpnessAmount = safe
        }
    }

    fun formatted(settings: AppSettings, advanced: Boolean): String {
        val current = value(settings)
        return when {
            this == EXPOSURE -> String.format(Locale.US, "%.1f", current)
            advanced -> String.format(Locale.US, "%.2f", current)
            else -> (current * 100f).roundToInt().toString()
        }
    }
}

/**
 * Camera-Pro-style video editor: all twelve adjustments stay visible in the 4x3 grid.
 * The ruler below is a continuous, tick-marked control. Every edit is sent immediately to
 * the shared CameraX GLES effect used by both the live preview and encoded video.
 */
@Composable
internal fun VideoEditPanel(
    settings: AppSettings,
    actions: CameraActions,
    modifier: Modifier = Modifier,
) {
    var advanced by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(VideoEditControl.EXPOSURE) }
    val control = selected
    val scrollState = rememberScrollState()

    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp))
            .background(EditorPanel)
            .border(
                1.dp,
                Color.White.copy(alpha = 0.19f),
                RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp),
            )
            .verticalScroll(scrollState)
            .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 58.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // The small grabber mirrors the original Camera Pro bottom sheet.
        Box(
            Modifier
                .align(Alignment.CenterHorizontally)
                .padding(bottom = 4.dp)
                .size(width = 42.dp, height = 4.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.24f)),
        )

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .clip(CircleShape)
                    .background(Color(0x553D3B40))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                EditorTab("Basic", selected = !advanced) {
                    advanced = false
                }
                EditorTab("Advanced", selected = advanced) {
                    advanced = true
                }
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
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Rounded.Refresh,
                    contentDescription = null,
                    tint = EditorYellow,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    "Reset",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        // Camera Pro's Basic view shows all twelve controls, not just the first four.
        VideoEditControl.entries.chunked(4).forEach { rowControls ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                rowControls.forEach { item ->
                    val active = item == control
                    Column(
                        Modifier
                            .weight(1f)
                            .height(70.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(if (active) Color(0x444A454E) else EditorTile)
                            .border(
                                if (active) 1.dp else 0.7.dp,
                                if (active) Color.White.copy(alpha = 0.34f)
                                else Color.White.copy(alpha = 0.09f),
                                RoundedCornerShape(20.dp),
                            )
                            .clickable {
                                selected = item
                                actions.haptic()
                            }
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            item.formatted(settings, advanced),
                            color = if (active) EditorYellow else Color.White,
                            fontSize = 21.sp,
                            lineHeight = 24.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            item.title,
                            color = if (active) EditorYellow.copy(alpha = 0.9f)
                            else Color.White.copy(alpha = 0.55f),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                        Box(
                            Modifier
                                .size(width = if (active) 18.dp else 1.dp, height = 2.dp)
                                .clip(CircleShape)
                                .background(if (active) EditorYellow else Color.Transparent),
                        )
                    }
                }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(27.dp))
                .background(Color(0x4D09090B))
                .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(27.dp))
                .padding(horizontal = 15.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(EditorYellow),
                )
                Text(
                    control.title,
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
                Text(
                    control.formatted(settings, advanced),
                    color = EditorYellow,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                )
            }

            VideoEditRuler(
                value = control.value(settings),
                valueRange = control.min..control.max,
                onValueChange = { value ->
                    control.update(settings, value)
                    actions.videoLookChanged()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun VideoEditRuler(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val normalized = (
        (value.coerceIn(valueRange.start, valueRange.endInclusive) - valueRange.start) /
            (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.0001f)
        ).coerceIn(0f, 1f)

    Box(
        modifier
            .height(42.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(Color(0x221E1E20))
            .border(1.dp, Color.White.copy(alpha = 0.13f), RoundedCornerShape(22.dp))
            .pointerInput(valueRange) {
                fun updateFromX(positionX: Float) {
                    val inset = 18.dp.toPx()
                    val trackWidth = (size.width - inset * 2f).coerceAtLeast(1f)
                    val fraction = ((positionX - inset) / trackWidth).coerceIn(0f, 1f)
                    latestOnValueChange(
                        valueRange.start + fraction * (valueRange.endInclusive - valueRange.start),
                    )
                }
                detectDragGestures(
                    onDragStart = { updateFromX(it.x) },
                ) { change, _ ->
                    change.consume()
                    updateFromX(change.position.x)
                }
            }
            .pointerInput(valueRange) {
                fun updateFromX(positionX: Float) {
                    val inset = 18.dp.toPx()
                    val trackWidth = (size.width - inset * 2f).coerceAtLeast(1f)
                    val fraction = ((positionX - inset) / trackWidth).coerceIn(0f, 1f)
                    latestOnValueChange(
                        valueRange.start + fraction * (valueRange.endInclusive - valueRange.start),
                    )
                }
                detectTapGestures { updateFromX(it.x) }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxWidth().height(34.dp)) {
            val inset = 18.dp.toPx()
            val left = inset
            val right = (size.width - inset).coerceAtLeast(left + 1f)
            val centerY = size.height / 2f
            val trackWidth = right - left

            drawLine(
                color = Color.White.copy(alpha = 0.13f),
                start = Offset(left, centerY),
                end = Offset(right, centerY),
                strokeWidth = 1.dp.toPx(),
                cap = StrokeCap.Round,
            )

            // Thirteen fixed graduations; quarter and centre marks are slightly longer.
            for (index in 0..12) {
                val x = left + trackWidth * index / 12f
                val major = index % 3 == 0
                val halfTick = (if (major) 6.dp else 3.dp).toPx()
                drawLine(
                    color = Color.White.copy(alpha = if (major) 0.42f else 0.25f),
                    start = Offset(x, centerY - halfTick),
                    end = Offset(x, centerY + halfTick),
                    strokeWidth = 1.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            val thumbX = left + trackWidth * normalized
            drawLine(
                color = EditorYellow,
                start = Offset(thumbX, centerY - 14.dp.toPx()),
                end = Offset(thumbX, centerY + 14.dp.toPx()),
                strokeWidth = 2.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun EditorTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(CircleShape)
            .background(if (selected) Color(0xFF6D6866) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 17.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) Color.White else Color.White.copy(alpha = 0.56f),
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
        )
    }
}
