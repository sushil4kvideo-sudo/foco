package io.github.realkhfan.foco.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.edit
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** "More light": Off, Night automatically when it's dark (default, like Pixel), or the flash. */
enum class FlashSetting { OFF, NIGHT_AUTO, ON }
enum class TimerSetting(val seconds: Int) { OFF(0), S3(3), S5(5), S10(10) }
enum class RatioSetting { WIDE_9_16, FULL_4_3 }
enum class ResolutionSetting { MP12, MP50 }
enum class GridSetting { NONE, THIRDS, FOURTHS, GOLDEN }
enum class VolumeKeyAction { SHUTTER, ZOOM, VOLUME }
enum class VideoResolution { FHD, UHD }

/** Video looks are rendered by the shared preview/recording GLES processor. */
enum class VideoFilterPreset(val title: String) {
    ORIGINAL("Original"), NATURAL("Natural"), VIVID("Vivid"), WARM("Warm"),
    COOL("Cool"), CINEMATIC("Cinema"), FILM("Film"), MONO("Mono"),
}

data class VideoLookParams(
    val tonality: Float = 0f,
    val saturation: Float = 0f,
    val contrast: Float = 0f,
    val exposure: Float = 0f,
    val temperature: Float = 0f,
    val tint: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val brightness: Float = 0f,
    val grain: Float = 0f,
    val clarity: Float = 0f,
    val sharpness: Float = 0f,
)
/** OFF disables digital stabilization, EIS uses the device's CameraX/HAL path, EIS_PLUS uses MGC YUV stabilization. */
enum class VideoStabilizationMode { OFF, EIS, EIS_PLUS }
/** AUTO = 30 fps that may drop to 24 in low light for brighter video. */
enum class FrameRate(val fps: Int) { AUTO(30), FPS30(30), FPS60(60) }

/** Settings that change how the camera has to be bound (or only how it behaves). */
enum class SettingKey(val needsRebind: Boolean) {
    FLASH(false), TIMER(false), MACRO(true), RATIO(true),
    RESOLUTION(true), RAW(true), LENS_SELECTION(true),
    VIDEO_RESOLUTION(true), FRAME_RATE(true), STABILIZATION(true), EIS_STRENGTH(true),
    EIS_LOOKAHEAD(true), HDR_VIDEO(true), TORCH(false),
    VIDEO_TUNING(false),
    LOCATION(false), SHUTTER_SOUND(false), HAPTICS(false), GRID(false), LEVEL(false),
    QR(true), ULTRA_HDR(true), MIRROR_FRONT(false), VOLUME_KEYS(false), STRIP_DEVICE_INFO(false),
    PROCESSING(true), ZOOM_DETAIL(false), QUICK_ACCESS(false), DIRTY_LENS(false),
}

/**
 * Persistent app settings. Every property is backed by Compose state, so the UI
 * recomposes as soon as a value changes, and by SharedPreferences, so it survives restarts.
 */
class AppSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("foco_settings", Context.MODE_PRIVATE)

    // Photo – General
    var flash by enumPref("flash", FlashSetting.NIGHT_AUTO)
    var timer by enumPref("timer", TimerSetting.OFF)
    var macro by boolPref("macro", false)
    var ratio by enumPref("ratio", RatioSetting.FULL_4_3)

    // Photo – Pro
    var resolution by enumPref("resolution", ResolutionSetting.MP12)
    var raw by boolPref("raw", false)
    var manualLens by boolPref("manual_lens", false)

    // Video
    var videoResolution by enumPref("video_resolution", VideoResolution.UHD)
    var frameRate by enumPref("frame_rate", FrameRate.FPS30)
    // Migrate the previous Off/Standard boolean into Camera-pro-style stabilization modes.
    private val legacyStabilizationDefault =
        if (prefs.getBoolean("stabilization", true)) VideoStabilizationMode.EIS_PLUS
        else VideoStabilizationMode.OFF
    var videoStabilizationMode by enumPref("video_stabilization_mode", legacyStabilizationDefault)
    var videoEisStrength by floatPref("video_eis_strength", 1f)
    var videoEisLookahead by intPref("video_eis_lookahead", 7, 0, 10)
    var hdrVideo by boolPref("hdr_video", false)
    /** 0 leaves the camera's own video noise-reduction tuning unchanged. */
    var videoNoiseReduction by intPref("video_noise_reduction", 0)
    /** 0 leaves the camera's own video edge/sharpness tuning unchanged. */
    var videoSharpness by intPref("video_sharpness", 0)
    var videoFilter by enumPref("video_filter", VideoFilterPreset.ORIGINAL)
    var videoTonality by floatPref("video_tonality", 0f, -1f, 1f)
    var videoSaturation by floatPref("video_saturation", 0f, -1f, 1f)
    var videoContrast by floatPref("video_contrast", 0f, -1f, 1f)
    var videoExposure by floatPref("video_exposure", 0f, -2f, 2f)
    var videoTemperature by floatPref("video_temperature", 0f, -1f, 1f)
    var videoTint by floatPref("video_tint", 0f, -1f, 1f)
    var videoHighlights by floatPref("video_highlights", 0f, -1f, 1f)
    var videoShadows by floatPref("video_shadows", 0f, -1f, 1f)
    var videoBrightness by floatPref("video_brightness", 0f, 0f, 1f)
    var videoGrain by floatPref("video_grain", 0f, 0f, 1f)
    var videoClarity by floatPref("video_clarity", 0f, -1f, 1f)
    var videoSharpnessAmount by floatPref("video_sharpness_amount", 0f, -1f, 1f)
    val videoLookParams: VideoLookParams
        get() = VideoLookParams(
            tonality = videoTonality,
            saturation = videoSaturation,
            contrast = videoContrast,
            exposure = videoExposure,
            temperature = videoTemperature,
            tint = videoTint,
            highlights = videoHighlights,
            shadows = videoShadows,
            brightness = videoBrightness,
            grain = videoGrain,
            clarity = videoClarity,
            sharpness = videoSharpnessAmount,
        )
    var torch by boolPref("torch", false)

    // App settings ("…" screen)
    var saveLocation by boolPref("save_location", false)
    var shutterSound by boolPref("shutter_sound", true)
    var haptics by boolPref("haptics", true)
    var grid by enumPref("grid", GridSetting.NONE)
    var level by boolPref("level", true)
    var qrDetection by boolPref("qr_detection", true)
    var ultraHdr by boolPref("ultra_hdr", true)
    var mirrorFront by boolPref("mirror_front", true)
    var volumeKeys by enumPref("volume_keys", VolumeKeyAction.SHUTTER)
    var stripDeviceInfo by boolPref("strip_device_info", false)

    // Processing and extras
    /** Multi-frame HDR / Night / sharper zoom made by Foco itself. */
    var processing by boolPref("processing", true)
    var zoomDetail by boolPref("zoom_detail", true)
    var quickAccess by boolPref("quick_access", false)
    var dirtyLens by boolPref("dirty_lens", true)

    private fun boolPref(key: String, default: Boolean) = object : ReadWriteProperty<Any?, Boolean> {
        private val state = mutableStateOf(prefs.getBoolean(key, default))
        override fun getValue(thisRef: Any?, property: KProperty<*>) = state.value
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) {
            state.value = value
            prefs.edit { putBoolean(key, value) }
        }
    }

    private fun intPref(key: String, default: Int, min: Int = 0, max: Int = 100) =
        object : ReadWriteProperty<Any?, Int> {
            private val state = mutableIntStateOf(prefs.getInt(key, default).coerceIn(min, max))
            override fun getValue(thisRef: Any?, property: KProperty<*>) = state.intValue
            override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) {
                val safeValue = value.coerceIn(min, max)
                state.intValue = safeValue
                prefs.edit { putInt(key, safeValue) }
            }
        }

    private fun floatPref(key: String, default: Float, min: Float = 0f, max: Float = 1f) =
        object : ReadWriteProperty<Any?, Float> {
            private val state = mutableFloatStateOf(prefs.getFloat(key, default).coerceIn(min, max))
            override fun getValue(thisRef: Any?, property: KProperty<*>) = state.floatValue
            override fun setValue(thisRef: Any?, property: KProperty<*>, value: Float) {
                val safeValue = value.takeIf { it.isFinite() }?.coerceIn(min, max) ?: default
                state.floatValue = safeValue
                prefs.edit { putFloat(key, safeValue) }
            }
        }

    private inline fun <reified E : Enum<E>> enumPref(key: String, default: E) =
        object : ReadWriteProperty<Any?, E> {
            private val state = mutableStateOf(
                prefs.getString(key, null)
                    ?.let { name -> enumValues<E>().firstOrNull { it.name == name } }
                    ?: default,
            )
            override fun getValue(thisRef: Any?, property: KProperty<*>) = state.value
            override fun setValue(thisRef: Any?, property: KProperty<*>, value: E) {
                state.value = value
                prefs.edit { putString(key, value.name) }
            }
        }
}
