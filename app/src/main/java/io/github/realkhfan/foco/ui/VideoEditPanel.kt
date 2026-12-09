package io.github.realkhfan.foco.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.realkhfan.foco.settings.AppSettings
import io.github.realkhfan.foco.settings.VideoFilterPreset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val EditorPanel = Color(0xF0252428)
private val EditorTile = Color(0x242F2D32)

/**
 * Camera Pro's Basic video recipe controls. Display values are deliberately separate
 * from Foco's normalized GPU parameters: this keeps Camera Pro's 0-centred scale and
 * its non-zero neutral points for saturation/contrast.
 */
private enum class VideoEditControl(
    val title: String,
    val min: Float,
    val max: Float,
    val signed: Boolean,
    val accent: Color,
) {
    TONE("Tone", -10f, 10f, true, Color(0xFFFFC46B)),
    SATURATION("Saturation", -10f, 10f, true, Color(0xFFFF668D)),
    CONTRAST("Contrast", -10f, 10f, true, Color(0xFFC18CFF)),
    EXPOSURE("Exposure", -2f, 2f, true, Color(0xFFFFD45C)),
    TEMPERATURE("Temperature", -10f, 10f, true, Color(0xFFFF9D57)),
    TINT("Tint", -10f, 10f, true, Color(0xFFE56CD8)),
    HIGHLIGHTS("Highlights", -10f, 10f, true, Color(0xFFFF8D74)),
    SHADOWS("Shadows", -10f, 10f, true, Color(0xFF748FFF)),
    BRIGHTNESS("Video Brightness", 0f, 10f, false, Color(0xFF4DD0E1)),
    GRAIN("Film Grain", 0f, 10f, false, Color(0xFFB7B7B7)),
    CLARITY("Clarity", -10f, 10f, true, Color(0xFF55D6C2)),
    SHARPNESS("Sharpness", -10f, 10f, true, Color(0xFF7BD7FF));

    fun value(settings: AppSettings): Float {
        val raw = when (this) {
            TONE -> settings.videoTonality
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
        return if (this == EXPOSURE) raw else raw * 10f
    }

    /** displayValue is Camera Pro's scale; Foco stores neutral-centred normalized deltas. */
    fun update(settings: AppSettings, displayValue: Float) {
        val safe = displayValue.takeIf { it.isFinite() }?.coerceIn(min, max) ?: 0f
        val raw = if (this == EXPOSURE) safe else safe / 10f
        when (this) {
            TONE -> settings.videoTonality = raw
            SATURATION -> settings.videoSaturation = raw
            CONTRAST -> settings.videoContrast = raw
            EXPOSURE -> settings.videoExposure = raw
            TEMPERATURE -> settings.videoTemperature = raw
            TINT -> settings.videoTint = raw
            HIGHLIGHTS -> settings.videoHighlights = raw
            SHADOWS -> settings.videoShadows = raw
            BRIGHTNESS -> settings.videoBrightness = raw
            GRAIN -> settings.videoGrain = raw
            CLARITY -> settings.videoClarity = raw
            SHARPNESS -> settings.videoSharpnessAmount = raw
        }
    }

    fun format(value: Float, precision: Boolean): String {
        if (this == EXPOSURE) {
            return if (abs(value) < 0.04f) "0.0"
            else String.format(Locale.US, "%+.1f", value)
        }
        if (precision) {
            return if (signed) String.format(Locale.US, "%+.2f", value)
            else String.format(Locale.US, "%.2f", value)
        }
        val rounded = value.roundToInt()
        return if (signed && rounded > 0) "+$rounded" else rounded.toString()
    }

    fun steps(precision: Boolean): List<Float> {
        if (!precision) {
            return when (this) {
                EXPOSURE -> exposureSteps
                else -> if (signed) (-10..10).map { it.toFloat() } else (0..10).map { it.toFloat() }
            }
        }
        val count = if (this == EXPOSURE) 40 else if (signed) 200 else 100
        return (0..count).map { min + (max - min) * it / count.toFloat() }
    }

    fun rulerTicks(): List<Float> = when (this) {
        EXPOSURE -> exposureSteps
        else -> if (signed) (-10..10).map { it.toFloat() } else (0..10).map { it.toFloat() }
    }

    companion object {
        val exposureSteps = listOf(
            -2.0f, -1.7f, -1.3f, -1.0f, -0.7f, -0.3f,
            0.0f,
            0.3f, 0.7f, 1.0f, 1.3f, 1.7f, 2.0f,
        )
    }
}

@Composable
internal fun VideoEditPanel(
    settings: AppSettings,
    actions: CameraActions,
    modifier: Modifier = Modifier,
) {
    var precision by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(VideoEditControl.EXPOSURE) }
    val control = selected
    val scrollState = rememberScrollState()

    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp))
            .background(EditorPanel)
            .border(
                1.dp,
                Color.White.copy(alpha = 0.16f),
                RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp),
            )
            .verticalScroll(scrollState)
            .padding(start = 16.dp, end = 16.dp, top = 9.dp, bottom = 54.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(
            Modifier
                .align(Alignment.CenterHorizontally)
                .padding(bottom = 3.dp)
                .size(width = 40.dp, height = 4.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.25f)),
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
                EditorTab("Basic", selected = !precision) {
                    precision = false
                }
                EditorTab("Advanced", selected = precision) {
                    precision = true
                }
            }

            Row(
                Modifier
                    .clip(CircleShape)
                    .background(Color(0x553D3B40))
                    .pointerInput(settings) {
                        detectTapGestures(onTap = {
                            settings.videoFilter = VideoFilterPreset.ORIGINAL
                            VideoEditControl.entries.forEach { it.update(settings, 0f) }
                            selected = VideoEditControl.EXPOSURE
                            actions.videoLookChanged()
                            actions.haptic()
                        })
                    }
                    .padding(horizontal = 15.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Rounded.Refresh,
                    contentDescription = null,
                    tint = Color(0xFFFFD45C),
                    modifier = Modifier.size(17.dp),
                )
                Text(
                    "Reset",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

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
                            .height(64.dp)
                            .clip(RoundedCornerShape(15.dp))
                            .background(if (active) item.accent.copy(alpha = 0.13f) else EditorTile)
                            .border(
                                if (active) 1.dp else 0.7.dp,
                                if (active) item.accent.copy(alpha = 0.72f)
                                else Color.White.copy(alpha = 0.10f),
                                RoundedCornerShape(15.dp),
                            )
                            .pointerInput(item) {
                                detectTapGestures(
                                    onTap = {
                                        selected = item
                                        actions.haptic()
                                    },
                                    onDoubleTap = {
                                        selected = item
                                        item.update(settings, 0f)
                                        actions.videoLookChanged()
                                        actions.haptic()
                                    },
                                )
                            }
                            .padding(horizontal = 3.dp, vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            item.format(item.value(settings), precision),
                            color = item.accent,
                            fontSize = 19.sp,
                            lineHeight = 21.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            item.title,
                            color = Color.White.copy(alpha = if (active) 0.92f else 0.60f),
                            fontSize = 10.sp,
                            lineHeight = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = if (item == VideoEditControl.BRIGHTNESS) 2 else 1,
                            softWrap = item == VideoEditControl.BRIGHTNESS,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                        Box(
                            Modifier
                                .size(width = if (active) 19.dp else 1.dp, height = 2.dp)
                                .clip(CircleShape)
                                .background(if (active) item.accent else Color.Transparent),
                        )
                    }
                }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(19.dp))
                .background(Color(0x4D09090B))
                .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(19.dp))
                .pointerInput(control) {
                    detectTapGestures(
                        onDoubleTap = {
                            control.update(settings, 0f)
                            actions.videoLookChanged()
                            actions.haptic()
                        },
                    )
                }
                .padding(horizontal = 13.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(control.accent),
                )
                Text(
                    control.title,
                    color = Color.White.copy(alpha = 0.90f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f).padding(start = 7.dp),
                )
                Text(
                    control.format(control.value(settings), precision),
                    color = control.accent,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
            }

            VideoEditRuler(
                displayValue = control.value(settings),
                steps = control.steps(precision),
                ticks = control.rulerTicks(),
                minimum = control.min,
                maximum = control.max,
                zeroValue = if (control.signed) 0f else control.min,
                accent = control.accent,
                onValueChange = { value ->
                    control.update(settings, value)
                    actions.videoLookChanged()
                },
                onDoubleTap = {
                    control.update(settings, 0f)
                    actions.videoLookChanged()
                    actions.haptic()
                },
                onStepHaptic = actions::haptic,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun VideoEditRuler(
    displayValue: Float,
    steps: List<Float>,
    ticks: List<Float>,
    minimum: Float,
    maximum: Float,
    zeroValue: Float,
    accent: Color,
    onValueChange: (Float) -> Unit,
    onDoubleTap: () -> Unit,
    onStepHaptic: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestSteps by rememberUpdatedState(steps)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnDoubleTap by rememberUpdatedState(onDoubleTap)
    val latestOnStepHaptic by rememberUpdatedState(onStepHaptic)
    val density = LocalDensity.current
    val insetPx = with(density) { 16.dp.toPx() }
    var lastStep by remember { mutableIntStateOf(-1) }

    fun updateFromX(x: Float, width: Float) {
        val inset = insetPx
        val left = inset.coerceAtMost(width * 0.2f)
        val trackWidth = (width - left * 2f).coerceAtLeast(1f)
        val fraction = ((x - left) / trackWidth).coerceIn(0f, 1f)
        val list = latestSteps
        if (list.isEmpty()) return
        val index = (fraction * (list.size - 1)).roundToInt().coerceIn(0, list.lastIndex)
        latestOnValueChange(list[index])
        if (index != lastStep) {
            lastStep = index
            latestOnStepHaptic()
        }
    }

    Box(
        modifier
            .height(34.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.035f))
            .pointerInput(minimum, maximum) {
                detectDragGestures(
                    onDragStart = { updateFromX(it.x, size.width.toFloat()) },
                ) { change, _ ->
                    change.consume()
                    updateFromX(change.position.x, size.width.toFloat())
                }
            }
            .pointerInput(minimum, maximum) {
                detectTapGestures(
                    onTap = { updateFromX(it.x, size.width.toFloat()) },
                    onDoubleTap = { latestOnDoubleTap() },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxWidth().height(34.dp)) {
            val inset = 16.dp.toPx()
            val left = inset
            val right = (size.width - inset).coerceAtLeast(left + 1f)
            val width = right - left
            val centerY = size.height / 2f
            val lastIndex = (steps.size - 1).coerceAtLeast(1)
            val zeroIndex = steps.indices.minByOrNull { abs(steps[it] - zeroValue) } ?: 0
            val selectedIndex = steps.indices.minByOrNull { abs(steps[it] - displayValue) } ?: 0
            val zeroX = left + width * zeroIndex / lastIndex.toFloat()
            val thumbX = left + width * selectedIndex / lastIndex.toFloat()

            drawLine(
                color = Color.White.copy(alpha = 0.13f),
                start = Offset(left, centerY),
                end = Offset(right, centerY),
                strokeWidth = 1.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = accent.copy(alpha = 0.72f),
                start = Offset(zeroX, centerY),
                end = Offset(thumbX, centerY),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
            )

            ticks.forEach { tick ->
                val tickIndex = steps.indices.minByOrNull { abs(steps[it] - tick) } ?: 0
                val x = left + width * tickIndex / lastIndex.toFloat()
                val isZero = abs(tick - zeroValue) < 0.001f
                val isMajor = if (minimum < zeroValue) {
                    if (maximum - minimum <= 4.001f) abs(tick - tick.roundToInt()) < 0.05f
                    else abs(tick % 5f) < 0.001f || isZero
                } else {
                    tick == minimum || tick == maximum || abs(tick - 5f) < 0.001f
                }
                val halfHeight = (if (isMajor) 6.dp else 3.dp).toPx()
                drawLine(
                    color = if (isZero) accent else Color.White.copy(alpha = if (isMajor) 0.52f else 0.28f),
                    start = Offset(x, centerY - halfHeight),
                    end = Offset(x, centerY + halfHeight),
                    strokeWidth = if (isZero) 1.5.dp.toPx() else 1.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            drawLine(
                color = accent,
                start = Offset(thumbX, centerY - 13.dp.toPx()),
                end = Offset(thumbX, centerY + 13.dp.toPx()),
                strokeWidth = 2.5.dp.toPx(),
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
            .pointerInput(label) { detectTapGestures(onTap = { onClick() }) }
            .padding(horizontal = 16.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) Color.White else Color.White.copy(alpha = 0.56f),
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp,
        )
    }
}
