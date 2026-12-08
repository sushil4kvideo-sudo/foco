package io.github.realkhfan.foco.stabilization

import android.content.Context
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.os.Build
import android.os.SystemClock
import android.os.Handler
import android.os.HandlerThread
import android.util.SizeF
import androidx.annotation.RequiresApi
import io.github.realkhfan.foco.utils.PLog
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean

const val STABILIZATION_ROW_COUNT = MgcEisNativeEngine.STRIP_COUNT
const val STABILIZATION_LOOKAHEAD_FRAME_COUNT = MgcEisNativeEngine.LOOKAHEAD_FRAME_COUNT
// Shared crop ceiling for native output, dropped frames, and the temporary camera-input fallback.
const val POSITION_LOCK_CROP_ZOOM = 2.5f
const val DEFAULT_VIDEO_EIS_CROP_ZOOM = 1.1111111f
// MGC profile 7 passes 1.0 to setStabilizationStrength. The value is consumed by the packed
// method-4 look-ahead pose blend; the outer full-grid feasibility correction is independent.
const val DEFAULT_VIDEO_STABILIZATION_STRENGTH = 1f
const val DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD = 7
const val MIN_VIDEO_STABILIZATION_LOOKAHEAD = 0
const val MAX_VIDEO_STABILIZATION_LOOKAHEAD = 10

fun normalizeStabilizationStrength(strength: Float): Float =
    if (strength.isFinite()) strength.coerceIn(0f, 1f) else DEFAULT_VIDEO_STABILIZATION_STRENGTH

fun normalizeStabilizationLookahead(lookahead: Int): Int =
    lookahead.coerceIn(MIN_VIDEO_STABILIZATION_LOOKAHEAD, MAX_VIDEO_STABILIZATION_LOOKAHEAD)

/** Last native output associated with the source frame at the stop boundary. */
internal fun stabilizationDrainTargetSequence(
    resultSequenceSnapshot: Long,
    lookaheadFrames: Int,
): Long = resultSequenceSnapshot + normalizeStabilizationLookahead(lookaheadFrames) + 1L

/** Oldest result can be released only after every active session has consumed it. */
internal fun minimumConsumedNativeResultSequence(sessionCursors: Collection<Long>): Long? =
    sessionCursors.minOrNull()

/**
 * MGC accepts an explicit front-facing flag and remaps front-camera gyro axes.
 * Timestamp synchronization and HAL-conflict checks still gate actual EIS+ operation.
 */
internal fun isMgcStabilizationLensFacingSupported(lensFacing: Int?): Boolean =
    lensFacing == CameraCharacteristics.LENS_FACING_BACK ||
        lensFacing == CameraCharacteristics.LENS_FACING_FRONT

enum class StabilizationUseCase(
    internal val defaultStrength: Float,
) {
    VIDEO(DEFAULT_VIDEO_STABILIZATION_STRENGTH),
    PHOTO_PREVIEW(DEFAULT_VIDEO_STABILIZATION_STRENGTH),
    POSITION_LOCK(DEFAULT_VIDEO_STABILIZATION_STRENGTH),
}

data class AlgorithmicStabilizationTransform(
    /** SENSOR_TIMESTAMP of the buffered image for which MGC emitted this transform. */
    val timestampNs: Long,
    /** MGC's 12 row-major forward vertex homographies, without inversion or interpolation. */
    val rowHomographies: FloatArray,
    /** SurfaceTexture crop associated with the buffered image, applied before the row mesh. */
    val cropRect: FloatArray,
    val hasPoseCoverage: Boolean,
    /** Applied source-engine correction after the crop feasibility constraint. */
    val appliedStrength: Float,
    val tripodMode: Boolean,
)

data class StabilizationFrame(
    val timestampNs: Long,
    /** Null means MGC explicitly dropped stabilization for this source frame. */
    val transform: AlgorithmicStabilizationTransform?,
    /** Exact Camera2 image whose SENSOR_TIMESTAMP equals [timestampNs]. */
    val image: StabilizationImage,
    /** True when native MGC holds a fixed virtual-camera pose. */
    val positionLock: Boolean = false,
    /** Current Position Lock software crop, shared with native output and dropped-frame fallback. */
    val positionLockCropZoom: Float = POSITION_LOCK_CROP_ZOOM,
    /** Sensor geometry captured with this exact frame's Camera2 metadata. */
    val sensorActiveArray: Rect? = null,
    val sensorCropRegion: Rect? = null,
)

/**
 * Reference-counted view of one Camera2 YUV image shared by preview and recording consumers.
 * The underlying [Image] stays open until every consumer has finished its synchronous GL upload.
 */
class StabilizationImage internal constructor(
    val timestampNs: Long,
    val width: Int,
    val height: Int,
    internal val image: Image,
    private val onClose: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) onClose()
    }
}

private data class CameraCalibration(
    val cameraId: String,
    val activeArray: Rect,
    val preCorrectionActiveArray: Rect,
    val physicalSizeMm: SizeF,
    val defaultVideoCropZoom: Float,
    val nominalLensIntrinsics: FloatArray?,
    val lensFacing: Int,
    val sensorOrientationDegrees: Int,
    val timestampSource: Int,
    val supportsOisSamples: Boolean,
    val supportsLensIntrinsicsSamples: Boolean,
)

private data class FrameMetadata(
    val timestampNs: Long,
    val exposureTimeNs: Long,
    val frameDurationNs: Long,
    val rollingShutterSkewNs: Long,
    val cropRegion: Rect,
    val focalLengthMm: Float,
)

private data class GyroSample(
    val timestampNs: Long,
    val x: Float,
    val y: Float,
    val z: Float,
)

private data class DynamicLensIntrinsics(
    val timestampNs: Long,
    val values: FloatArray,
)

@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
private fun readDynamicLensIntrinsics(
    physicalResult: CaptureResult?,
    logicalResult: CaptureResult,
): List<DynamicLensIntrinsics> =
    (physicalResult?.get(CaptureResult.STATISTICS_LENS_INTRINSICS_SAMPLES)
        ?: logicalResult.get(CaptureResult.STATISTICS_LENS_INTRINSICS_SAMPLES))
        .orEmpty()
        .map { sample ->
            DynamicLensIntrinsics(
                timestampNs = sample.timestampNanos,
                values = sample.lensIntrinsics.copyOf(),
            )
        }

private fun isPlausibleDynamicLensIntrinsics(
    sample: DynamicLensIntrinsics,
    calibration: CameraCalibration,
): Boolean {
    val nominal = calibration.nominalLensIntrinsics ?: return false
    val values = sample.values
    if (sample.timestampNs <= 0L || values.size != 5 || values.any { !it.isFinite() }) {
        return false
    }
    val fxRatio = values[0] / nominal[0]
    val fyRatio = values[1] / nominal[1]
    val preWidth = calibration.preCorrectionActiveArray.width().coerceAtLeast(1)
    val preHeight = calibration.preCorrectionActiveArray.height().coerceAtLeast(1)
    return fxRatio in 0.5f..2f && fyRatio in 0.5f..2f &&
        kotlin.math.abs(values[2] - nominal[2]) <= preWidth * 0.25f &&
        kotlin.math.abs(values[3] - nominal[3]) <= preHeight * 0.25f &&
        kotlin.math.abs(values[4] - nominal[4]) <= preWidth * 0.25f
}

private fun magnifyDynamicLensIntrinsics(
    values: FloatArray,
    nominal: FloatArray?,
    magnification: Float,
): FloatArray {
    if (magnification <= MIN_EXTERNAL_LENS_MAGNIFICATION ||
        nominal == null || nominal.size != 5 || values.size != 5
    ) {
        return values
    }
    return values.copyOf().also { adjusted ->
        // The native engine applies dynamic fx/fy as ratios against the nominal calibration;
        // the frame's effective focal length already carries the external magnification. Keep
        // those ratios unchanged and magnify only the OIS-induced optical-center/skew deltas.
        adjusted[2] = nominal[2] + (values[2] - nominal[2]) * magnification
        adjusted[3] = nominal[3] + (values[3] - nominal[3]) * magnification
        adjusted[4] = nominal[4] + (values[4] - nominal[4]) * magnification
    }
}

private data class SequencedNativeResult(
    val sequence: Long,
    val result: MgcEisNativeEngine.FrameResult,
    val activeArray: Rect?,
    val cropRegion: Rect?,
)

private class BufferedStabilizationImage(
    val image: Image,
    val closeImage: () -> Unit,
    val owner: StabilizationImageReader?,
    val width: Int,
    val height: Int,
    val pendingSessionIds: MutableSet<Long>,
    var acquiredLeaseCount: Int = 0,
)

/**
 * Source reconstruction of MGC's htd frame feeder around Photon's native EIS implementation.
 *
 * Camera metadata, calibrated gyro samples and optional OIS samples are held until they cross the
 * next timestamped image boundary. Reconstructed profile 7 then supplies a seven-frame
 * look-ahead. Preview and recording sessions share the feeder, source image and
 * result stream.
 */
class RealtimeStabilizationCoordinator(context: Context) {
    companion object {
        private const val TAG = "RealtimeStabilization"
        private const val SOURCE_DEAD_TIMEOUT_NS = 1_000_000_000L
        private const val MAX_RESULT_COUNT = 90
        private const val MAX_METADATA_COUNT = 90
        private const val MAX_PENDING_GYRO_COUNT = 4096
        private const val HAL_STABILIZATION_CONFLICT_CONFIRMATION_FRAME_COUNT = 3
        // Wait through the seven-frame native lookahead plus a small margin for delayed HAL OIS samples.
        private const val HAL_OPTICAL_CORRECTION_PROBE_FRAME_COUNT =
            DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD + 3
        private const val MIN_OPTICAL_CORRECTION_SAMPLES_PER_FRAME = 2
        private const val DIAGNOSTIC_30FPS_INTERVAL_NS = 1_000_000_000L / 30L
        // Capacity must cover the largest selectable lookahead, not only the native profile's
        // seven-frame default. The extra headroom absorbs Camera2 metadata/image callback skew.
        internal const val STABILIZATION_IMAGE_BUFFER_HEADROOM = 8
        internal const val MAX_BUFFERED_STABILIZATION_IMAGES =
            MAX_VIDEO_STABILIZATION_LOOKAHEAD + STABILIZATION_IMAGE_BUFFER_HEADROOM
        const val STABILIZATION_IMAGE_READER_MAX_IMAGES =
            MAX_BUFFERED_STABILIZATION_IMAGES + 2
    }

    private val sensorManager = context.applicationContext
        .getSystemService(Context.SENSOR_SERVICE) as SensorManager
    // MGC's EIS path requests Android sensor type 4: the calibrated gyroscope.
    private val gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val nativeEngine = MgcEisNativeEngine(context.applicationContext.cacheDir)
    private val lock = Any()
    private val pendingGyroSamples = ArrayDeque<GyroSample>()
    private val frameMetadata = LinkedHashMap<Long, FrameMetadata>()
    private val frameBoundaries = ArrayList<Long>()
    private val nativeResults = ArrayDeque<SequencedNativeResult>()
    private val bufferedImages = LinkedHashMap<Long, BufferedStabilizationImage>()
    private val activeSessions = LinkedHashMap<Long, (() -> Unit)?>()
    // Per-consumer cursors prevent the shared result queue from retaining already-consumed frames.
    private val sessionResultCursors = LinkedHashMap<Long, Long>()

    @Volatile
    private var calibration: CameraCalibration? = null

    /** Last sensor profile configured, including temporarily unsupported physical lenses. */
    private var lastConfiguredCameraId: String? = null
    private var cameraReconfigurationPending = false

    @Volatile
    private var externalLensStabilizationConfig = ExternalLensStabilizationConfig.Disabled

    @Volatile
    private var gyroSourceReady = false

    @Volatile
    private var halStabilizationConflictDetected = false

    private var activeSessionCount = 0
    private var nextSessionId = 1L
    private var sensorThread: HandlerThread? = null
    private var nativeFrameWidth = 0
    private var nativeFrameHeight = 0
    private var nativeStrength = 0f
    private var nativeLookaheadFrames = DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD
    private var nativePositionLockEnabled = false
    private var nativePositionLockCropZoom = POSITION_LOCK_CROP_ZOOM
    private var nativeDefaultVideoCropZoom = DEFAULT_VIDEO_EIS_CROP_ZOOM
    private var gyroFeedBoundaryNs = 0L
    private var lastProcessedGyroTimestampNs = 0L
    private var lastOpticalCorrectionTimestampNs = 0L
    private var latestMetadataTimestampNs = 0L
    private var lastFrameBoundaryNs = 0L
    private var resultSequence = 0L
    private var boundaryCount = 0L
    private var nativeFrameAttemptCount = 0L
    private var captureResultCount = 0L
    // Cumulative EIS+ feeder diagnostics, reset with the camera timestamp timeline.
    private var diagnosticImageFrames = 0L
    private var diagnosticCaptureResultFrames = 0L
    private var diagnosticBoundaryFrames = 0L
    private var diagnosticNativeProcessCount = 0L
    private var diagnosticImageTimestampGapEvents = 0L
    private var diagnosticImageEstimatedMissing = 0L
    private var diagnosticLastImageTimestampNs = 0L
    private var diagnosticCaptureTimestampGapEvents = 0L
    private var diagnosticCaptureEstimatedMissing = 0L
    private var diagnosticLastCaptureTimestampNs = 0L
    private var diagnosticCaptureFrameDurationCount = 0L
    private var diagnosticCaptureFrameDurationTotalNs = 0L
    private var diagnosticCaptureFrameDurationMinNs = Long.MAX_VALUE
    private var diagnosticCaptureFrameDurationMaxNs = 0L
    private var diagnosticCaptureExposureCount = 0L
    private var diagnosticCaptureExposureTotalNs = 0L
    private var diagnosticCaptureExposureMaxNs = 0L
    private var diagnosticRequestedAeFpsRange = "unavailable"
    private var diagnosticActualAeFpsRange = "unavailable"
    private var diagnosticMissingMetadata = 0L
    private var diagnosticNativePending = 0L
    private var diagnosticNativeStabilized = 0L
    private var diagnosticNativeDropped = 0L
    private var diagnosticNativeProcessTotalNs = 0L
    private var diagnosticNativeProcessMaxNs = 0L
    private var diagnosticImageQueueOverflow = 0L
    private var diagnosticResultImageMissing = 0L
    private var diagnosticResultQueueTrimmed = 0L
    private var consecutiveHalStabilizationConflictCount = 0
    private var rawGyroCallbackCount = 0L
    private var opticalCorrectionSourceActive = false
    private var dynamicLensIntrinsicsSourceActive = false
    private var lastLoggedBoundaryCount = -1L
    private var lastLoggedGateBoundaryCount = -1L

    var onEnhancedStabilizationUnavailable: (() -> Unit)? = null

    val isGyroscopeAvailable: Boolean
        get() = gyroSensor != null

    /**
     * Keep legacy OIS telemetry enabled as a runtime probe even when static metadata claims that
     * OIS is unavailable. Some HALs ignore an OFF request while omitting OIS from the mode list;
     * without this probe EIS+ would discard the only correction stream it could potentially fuse.
     */
    val shouldRequestOisSamples: Boolean
        get() = calibration?.supportsLensIntrinsicsSamples != true

    /** True after this acquisition has received its first monotonic calibrated gyro sample. */
    val isPoseSourceReady: Boolean
        get() = gyroSourceReady

    fun setExternalLensStabilizationConfig(config: ExternalLensStabilizationConfig) {
        val normalized = config.normalized()
        if (externalLensStabilizationConfig == normalized) return
        externalLensStabilizationConfig = normalized
        PLog.i(
            TAG,
            if (normalized.isEnabled) {
                "MGC external lens stabilization enabled: " +
                    "camera=${normalized.physicalCameraId}, " +
                    "magnification=${normalized.magnification}x"
            } else {
                "MGC external lens stabilization disabled"
            },
        )
    }

    val isCurrentCameraSupported: Boolean
        get() {
            val current = calibration
            return !halStabilizationConflictDetected &&
                isGyroscopeAvailable && current != null &&
                isMgcStabilizationLensFacingSupported(current.lensFacing) &&
                current.timestampSource ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        }

    fun isCameraSupported(
        characteristics: CameraCharacteristics,
        timingCharacteristics: CameraCharacteristics = characteristics,
    ): Boolean {
        val lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING)
            ?: timingCharacteristics.get(CameraCharacteristics.LENS_FACING)
        val timestampSource = timingCharacteristics.get(
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE,
        ) ?: CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN
        val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val physicalSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        return isGyroscopeAvailable && activeArray != null && physicalSize != null &&
            isMgcStabilizationLensFacingSupported(lensFacing) &&
            timestampSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            rawGyroCallbackCount += 1L
            if (rawGyroCallbackCount <= 3L || rawGyroCallbackCount % 500L == 0L) {
                PLog.i(
                    TAG,
                    "MGC raw gyro callback #$rawGyroCallbackCount: " +
                        "sensorType=${event.sensor.type}, values=${event.values.size}, " +
                        "ts=${event.timestamp}",
                )
            }
            if (event.values.size < 3) return
            val mapped = remapMgcGyro(
                x = event.values[0],
                y = event.values[1],
                z = event.values[2],
                calibration = calibration,
            )
            synchronized(lock) {
                if (activeSessionCount <= 0) return
                val previousTimestampNs = pendingGyroSamples.lastOrNull()?.timestampNs
                    ?: lastProcessedGyroTimestampNs
                if (event.timestamp <= previousTimestampNs) return
                pendingGyroSamples.addLast(
                    GyroSample(event.timestamp, mapped.first, mapped.second, mapped.third),
                )
                gyroSourceReady = true
                while (pendingGyroSamples.size > MAX_PENDING_GYRO_COUNT) {
                    pendingGyroSamples.removeFirst()
                }
                feedGyroThroughBoundaryLocked()
                drainFramesLocked(lastFrameBoundaryNs)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun configureCamera(
        cameraId: String,
        characteristics: CameraCharacteristics,
        timingCharacteristics: CameraCharacteristics = characteristics,
        defaultVideoCropZoom: Float = DEFAULT_VIDEO_EIS_CROP_ZOOM,
    ): Boolean {
        val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val physicalSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (activeArray == null || physicalSize == null) {
            val cameraChanged = synchronized(lock) {
                val changed = lastConfiguredCameraId?.let { it != cameraId } == true
                lastConfiguredCameraId = cameraId
                calibration = null
                halStabilizationConflictDetected = false
                consecutiveHalStabilizationConflictCount = 0
                if (changed) resetFramePipelineForCameraSwitchLocked(null)
                changed
            }
            return cameraChanged
        }
        val normalizedDefaultVideoCropZoom = defaultVideoCropZoom
            .takeIf { it.isFinite() }?.coerceIn(1f, 2f) ?: DEFAULT_VIDEO_EIS_CROP_ZOOM
        val nominalLensIntrinsics = characteristics.get(
            CameraCharacteristics.LENS_INTRINSIC_CALIBRATION,
        )?.takeIf { values ->
            values.size == 5 && values.all(Float::isFinite) &&
                values[0] > 0f && values[1] > 0f
        }?.copyOf()
        val resultKeyNames = buildSet {
            characteristics.availableCaptureResultKeys.mapTo(this) { it.name }
            timingCharacteristics.availableCaptureResultKeys.mapTo(this) { it.name }
        }
        val requestKeyNames = timingCharacteristics.availableCaptureRequestKeys
            .mapTo(hashSetOf()) { it.name }
        val availableOisDataModes = timingCharacteristics.get(
            CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES,
        ) ?: characteristics.get(
            CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES,
        ) ?: intArrayOf()
        val supportsOisSamples =
            resultKeyNames.contains(CaptureResult.STATISTICS_OIS_SAMPLES.name) &&
                requestKeyNames.contains(CaptureRequest.STATISTICS_OIS_DATA_MODE.name) &&
                availableOisDataModes.contains(CaptureRequest.STATISTICS_OIS_DATA_MODE_ON)
        val supportsLensIntrinsicsSamples = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            nominalLensIntrinsics != null &&
            resultKeyNames.contains(CaptureResult.STATISTICS_LENS_INTRINSICS_SAMPLES.name)
        val nextCalibration = CameraCalibration(
            cameraId = cameraId,
            activeArray = Rect(activeArray),
            preCorrectionActiveArray = Rect(
                characteristics.get(
                    CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE,
                ) ?: activeArray,
            ),
            physicalSizeMm = physicalSize,
            defaultVideoCropZoom = normalizedDefaultVideoCropZoom,
            nominalLensIntrinsics = nominalLensIntrinsics,
            lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING)
                ?: timingCharacteristics.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK,
            sensorOrientationDegrees = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)
                ?: timingCharacteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)
                ?: 0,
            timestampSource = timingCharacteristics.get(
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE,
            ) ?: CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN,
            supportsOisSamples = supportsOisSamples,
            supportsLensIntrinsicsSamples = supportsLensIntrinsicsSamples,
        )
        val cameraChanged = synchronized(lock) {
            val changed = lastConfiguredCameraId?.let { it != cameraId } == true
            lastConfiguredCameraId = cameraId
            calibration = nextCalibration
            halStabilizationConflictDetected = false
            consecutiveHalStabilizationConflictCount = 0
            if (changed) resetFramePipelineForCameraSwitchLocked(nextCalibration)
            changed
        }
        PLog.i(
            TAG,
            "MGC camera calibration: camera=$cameraId, active=$activeArray, physical=$physicalSize, " +
                "orientation=${nextCalibration.sensorOrientationDegrees}, " +
                "facing=${nextCalibration.lensFacing}, timestampSource=${nextCalibration.timestampSource}, " +
                "defaultVideoCrop=${nextCalibration.defaultVideoCropZoom}x, " +
                "oisSamples=$supportsOisSamples, " +
                "lensIntrinsicsSamples=$supportsLensIntrinsicsSamples, " +
                "externalMagnification=" +
                externalLensStabilizationConfig.magnificationFor(cameraId),
        )
        return cameraChanged
    }
    fun submitCaptureResult(
        result: CaptureResult,
        request: CaptureRequest? = null,
        outputPhysicalCameraId: String? = null,
    ) {
        val totalResult = result as? TotalCaptureResult
        val resultPhysicalCameraId = outputPhysicalCameraId
            ?: totalResult?.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        val physicalResult = resultPhysicalCameraId?.let {
            totalResult?.physicalCameraResults?.get(it)
        }
        fun <T> value(key: CaptureResult.Key<T>): T? =
            physicalResult?.get(key) ?: result.get(key)

        val currentCalibration = calibration ?: return
        val stabilizationCameraId = resultPhysicalCameraId ?: currentCalibration.cameraId
        val externalMagnification = externalLensStabilizationConfig
            .magnificationFor(stabilizationCameraId)
        val timestampNs = value(CaptureResult.SENSOR_TIMESTAMP) ?: return
        val reportedFocalLengthMm = value(CaptureResult.LENS_FOCAL_LENGTH)
            ?.coerceAtLeast(0f) ?: 0f
        val requestedAeFpsRange = request
            ?.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)
            ?.toString() ?: "unavailable"
        val actualAeFpsRange = value(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
            ?.toString() ?: "unavailable"
        val metadata = FrameMetadata(
            timestampNs = timestampNs,
            exposureTimeNs = value(CaptureResult.SENSOR_EXPOSURE_TIME)?.coerceAtLeast(0L) ?: 0L,
            // This is the duration used by the completed sensor frame, not the requested FPS.
            frameDurationNs = value(CaptureResult.SENSOR_FRAME_DURATION)
                ?.coerceAtLeast(0L) ?: 0L,
            rollingShutterSkewNs = value(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)
                ?.coerceAtLeast(0L) ?: 0L,
            cropRegion = value(CaptureResult.SCALER_CROP_REGION)?.let(::Rect)
                ?: Rect(currentCalibration.activeArray),
            focalLengthMm = reportedFocalLengthMm * externalMagnification,
        )
        val oisSamples = value(CaptureResult.STATISTICS_OIS_SAMPLES).orEmpty()
        val dynamicLensIntrinsics = if (
            currentCalibration.supportsLensIntrinsicsSamples &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM
        ) {
            readDynamicLensIntrinsics(physicalResult, result)
        } else {
            emptyList()
        }
        synchronized(lock) {
            captureResultCount += 1L
            diagnosticCaptureResultFrames += 1L
            diagnosticRequestedAeFpsRange = requestedAeFpsRange
            diagnosticActualAeFpsRange = actualAeFpsRange
            if (metadata.frameDurationNs > 0L) {
                diagnosticCaptureFrameDurationCount += 1L
                diagnosticCaptureFrameDurationTotalNs += metadata.frameDurationNs
                diagnosticCaptureFrameDurationMinNs = minOf(
                    diagnosticCaptureFrameDurationMinNs,
                    metadata.frameDurationNs,
                )
                diagnosticCaptureFrameDurationMaxNs = maxOf(
                    diagnosticCaptureFrameDurationMaxNs,
                    metadata.frameDurationNs,
                )
            }
            if (metadata.exposureTimeNs > 0L) {
                diagnosticCaptureExposureCount += 1L
                diagnosticCaptureExposureTotalNs += metadata.exposureTimeNs
                diagnosticCaptureExposureMaxNs = maxOf(
                    diagnosticCaptureExposureMaxNs,
                    metadata.exposureTimeNs,
                )
            }
            val requestedVideoStabilization = request?.get(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            )
            val actualVideoStabilization = value(
                CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE,
            )
            val requestedOpticalStabilization = request?.get(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            )
            val actualOpticalStabilization = value(
                CaptureResult.LENS_OPTICAL_STABILIZATION_MODE,
            )
            val requestedOisDataMode = request?.get(
                CaptureRequest.STATISTICS_OIS_DATA_MODE,
            )
            var acceptedOpticalCorrectionSamples = 0
            // API-35 intrinsics already include every OIS/focus/zoom contribution. Once that
            // source is advertised, never stack or alternate legacy OIS shifts on top of it.
            if (currentCalibration.supportsLensIntrinsicsSamples) {
                dynamicLensIntrinsics.sortedBy(DynamicLensIntrinsics::timestampNs).forEach { sample ->
                    if (!isPlausibleDynamicLensIntrinsics(sample, currentCalibration) ||
                        (lastOpticalCorrectionTimestampNs > 0L &&
                            sample.timestampNs <= lastOpticalCorrectionTimestampNs)
                    ) {
                        return@forEach
                    }
                    if (nativeEngine.processLensIntrinsics(
                            intrinsics = magnifyDynamicLensIntrinsics(
                                values = sample.values,
                                nominal = currentCalibration.nominalLensIntrinsics,
                                magnification = externalMagnification,
                            ),
                            timestampNs = sample.timestampNs,
                            cameraType = 0,
                        )
                    ) {
                        lastOpticalCorrectionTimestampNs = sample.timestampNs
                        opticalCorrectionSourceActive = true
                        dynamicLensIntrinsicsSourceActive = true
                        acceptedOpticalCorrectionSamples += 1
                    }
                }
            } else {
                oisSamples.forEach { sample ->
                    if (!sample.xshift.isFinite() || !sample.yshift.isFinite() ||
                        sample.timestamp <= 0L ||
                        kotlin.math.abs(sample.xshift) >
                        currentCalibration.preCorrectionActiveArray.width() * 0.25f ||
                        kotlin.math.abs(sample.yshift) >
                        currentCalibration.preCorrectionActiveArray.height() * 0.25f ||
                        (lastOpticalCorrectionTimestampNs > 0L &&
                            sample.timestamp <= lastOpticalCorrectionTimestampNs)
                    ) {
                        return@forEach
                    }
                    if (nativeEngine.processLensOffset(
                            xShiftPixels = sample.xshift * externalMagnification,
                            yShiftPixels = sample.yshift * externalMagnification,
                            timestampNs = sample.timestamp,
                            cameraType = 0,
                        )
                    ) {
                        lastOpticalCorrectionTimestampNs = sample.timestamp
                        opticalCorrectionSourceActive = true
                        acceptedOpticalCorrectionSamples += 1
                    }
                }
            }
            val opticalCorrectionAccepted = acceptedOpticalCorrectionSamples >=
                MIN_OPTICAL_CORRECTION_SAMPLES_PER_FRAME
            if (activeSessionCount > 0 &&
                (captureResultCount <= 3L || captureResultCount % 30L == 0L)
            ) {
                PLog.i(
                    TAG,
                    "MGC CaptureResult #$captureResultCount: ts=$timestampNs, " +
                        "camera=$stabilizationCameraId, " +
                        "reportedFocal=$reportedFocalLengthMm, " +
                        "externalMagnification=$externalMagnification, " +
                        "effectiveFocal=${metadata.focalLengthMm}, " +
                        "requestedVideoStabilization=" +
                        requestedVideoStabilization +
                        ", requestedOpticalStabilization=" +
                        requestedOpticalStabilization +
                        ", requestedOisDataMode=" +
                        requestedOisDataMode +
                        ", actualVideoStabilization=" +
                        actualVideoStabilization +
                        ", actualOpticalStabilization=" +
                        actualOpticalStabilization +
                        ", oisSamples=${oisSamples.size}" +
                        ", lensIntrinsicsSamples=${dynamicLensIntrinsics.size}" +
                        ", opticalCorrectionAccepted=$opticalCorrectionAccepted" +
                        ", acceptedCorrectionSamples=$acceptedOpticalCorrectionSamples",
                )
            }
            if (detectHalStabilizationConflictLocked(
                    actualVideoMode = actualVideoStabilization,
                    requestedOpticalMode = requestedOpticalStabilization,
                    actualOpticalMode = actualOpticalStabilization,
                    opticalCorrectionAccepted = opticalCorrectionAccepted,
                )
            ) {
                disableEnhancedStabilizationLocked(
                    requestedVideoMode = requestedVideoStabilization,
                    actualVideoMode = actualVideoStabilization,
                    requestedOpticalMode = requestedOpticalStabilization,
                    actualOpticalMode = actualOpticalStabilization,
                )
                return@synchronized
            }
            if (diagnosticLastCaptureTimestampNs > 0L &&
                timestampNs > diagnosticLastCaptureTimestampNs
            ) {
                val deltaNs = timestampNs - diagnosticLastCaptureTimestampNs
                if (deltaNs > DIAGNOSTIC_30FPS_INTERVAL_NS * 3L / 2L) {
                    diagnosticCaptureTimestampGapEvents += 1L
                    diagnosticCaptureEstimatedMissing +=
                        (deltaNs / DIAGNOSTIC_30FPS_INTERVAL_NS - 1L).coerceAtLeast(0L)
                }
            }
            diagnosticLastCaptureTimestampNs = timestampNs
            frameMetadata[timestampNs] = metadata
            latestMetadataTimestampNs = maxOf(latestMetadataTimestampNs, timestampNs)
            trimOldest(frameMetadata, MAX_METADATA_COUNT)
            drainFramesLocked(lastFrameBoundaryNs)
        }
    }

    fun createSession(
        useCase: StabilizationUseCase,
        strength: Float = useCase.defaultStrength,
        frameWidth: Int = 1920,
        frameHeight: Int = 1080,
        lookaheadFrames: Int = DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD,
        positionLockCropZoom: Float = POSITION_LOCK_CROP_ZOOM,
        onFrameAvailable: (() -> Unit)? = null,
    ): Session = Session(
        coordinator = this,
        sessionId = synchronized(lock) { nextSessionId++ },
        strength = normalizeStabilizationStrength(strength),
        frameWidth = frameWidth,
        frameHeight = frameHeight,
        lookaheadFrames = normalizeStabilizationLookahead(lookaheadFrames),
        positionLockCropZoom = if (useCase == StabilizationUseCase.POSITION_LOCK) {
            positionLockCropZoom.takeIf { it.isFinite() }?.coerceIn(1f, 10f) ?: POSITION_LOCK_CROP_ZOOM
        } else {
            POSITION_LOCK_CROP_ZOOM
        },
        useCase = useCase,
        onFrameAvailable = onFrameAvailable,
    )

    /**
     * Accepts every ImageReader image in FIFO order. This is the only EIS frame-boundary source:
     * SurfaceTexture callbacks are presentation signals and must never advance the native feeder.
     */
    internal fun submitStabilizationImage(image: StabilizationImageReader.AcquiredImage) {
        submitStabilizationImage(
            image = image.image,
            width = image.width,
            height = image.height,
            timestampNs = image.timestampNs,
            owner = image.owner,
            closeImage = image::close,
        )
    }

    /** Accepts a CameraX YUV ImageProxy-backed Image while retaining ImageProxy ownership. */
    internal fun submitStabilizationImage(
        image: Image,
        width: Int,
        height: Int,
        timestampNs: Long,
        closeImage: () -> Unit,
    ) {
        submitStabilizationImage(image, width, height, timestampNs, null, closeImage)
    }

    private fun submitStabilizationImage(
        image: Image,
        width: Int,
        height: Int,
        timestampNs: Long,
        owner: StabilizationImageReader?,
        closeImage: () -> Unit,
    ) {
        synchronized(lock) {
            if (owner?.isClosed == true || activeSessionCount <= 0 || timestampNs <= 0L ||
                width <= 0 || height <= 0
            ) {
                closeImage()
                return
            }
            if (width != nativeFrameWidth || height != nativeFrameHeight) {
                val previousWidth = nativeFrameWidth
                val previousHeight = nativeFrameHeight
                val restarted = reconfigureNativeInputSizeLocked(width, height)
                PLog.i(
                    TAG,
                    "MGC input geometry changed: ${previousWidth}x${previousHeight} -> " +
                        "${width}x${height}, reinitialized=$restarted; " +
                        "dropping transition frame",
                )
                closeImage()
                return
            }
            cameraReconfigurationPending = false
            diagnosticImageFrames += 1L
            if (diagnosticLastImageTimestampNs > 0L &&
                timestampNs > diagnosticLastImageTimestampNs
            ) {
                val deltaNs = timestampNs - diagnosticLastImageTimestampNs
                if (deltaNs > DIAGNOSTIC_30FPS_INTERVAL_NS * 3L / 2L) {
                    diagnosticImageTimestampGapEvents += 1L
                    diagnosticImageEstimatedMissing +=
                        (deltaNs / DIAGNOSTIC_30FPS_INTERVAL_NS - 1L).coerceAtLeast(0L)
                }
            }
            diagnosticLastImageTimestampNs = timestampNs
            bufferedImages.remove(timestampNs)?.let(::retireBufferedImageLocked)
            bufferedImages[timestampNs] = BufferedStabilizationImage(
                image = image,
                closeImage = closeImage,
                owner = owner,
                width = width,
                height = height,
                pendingSessionIds = activeSessions.keys.toMutableSet(),
            )
            trimBufferedImagesLocked()
            onFrameBoundaryLocked(timestampNs)
        }
    }

    internal fun discardStabilizationImages(reader: StabilizationImageReader) {
        synchronized(lock) {
            val iterator = bufferedImages.values.iterator()
            while (iterator.hasNext()) {
                val buffered = iterator.next()
                if (buffered.owner === reader) {
                    iterator.remove()
                    retireBufferedImageLocked(buffered)
                }
            }
        }
    }

    private fun retireBufferedImageLocked(buffered: BufferedStabilizationImage) {
        buffered.pendingSessionIds.clear()
        if (buffered.acquiredLeaseCount == 0) buffered.closeImage()
    }

    internal fun currentPositionLockCropZoom(): Float = synchronized(lock) {
        nativePositionLockCropZoom
    }

    /** Current lens-specific crop used by the ordinary video EIS output path. */
    internal fun currentDefaultVideoCropZoom(): Float = synchronized(lock) {
        calibration?.defaultVideoCropZoom
            ?.takeIf { it.isFinite() && it > 0f }
            ?: nativeDefaultVideoCropZoom
    }

    /**
     * Updates the crop on the running native engine. A crop-only zoom change must not tear down
     * the gyro queues, pose anchor, buffered images, or active preview/encoder sessions.
     */
    internal fun updatePositionLockCropZoom(zoomRatio: Float): Boolean = synchronized(lock) {
        val safeZoom = zoomRatio.takeIf { it.isFinite() }?.coerceIn(1f, 10f)
            ?: POSITION_LOCK_CROP_ZOOM
        if (!nativePositionLockEnabled) return@synchronized false
        if (kotlin.math.abs(nativePositionLockCropZoom - safeZoom) <= 0.0001f) {
            return@synchronized true
        }
        if (activeSessions.isEmpty()) {
            nativePositionLockCropZoom = safeZoom
            return@synchronized true
        }
        val updated = nativeEngine.updatePositionLockCropZoom(safeZoom)
        if (updated) {
            nativePositionLockCropZoom = safeZoom
        } else {
            PLog.e(TAG, "Unable to update live Position Lock crop zoom: $safeZoom")
        }
        updated
    }

    private fun acquire(
        sessionId: Long,
        onFrameAvailable: (() -> Unit)?,
        frameWidth: Int,
        frameHeight: Int,
        strength: Float,
        lookaheadFrames: Int,
        positionLockEnabled: Boolean,
        positionLockCropZoom: Float,
    ): Long? = synchronized(lock) {
        if (!isCurrentCameraSupported) return null
        val currentCalibration = calibration ?: return null
        val normalizedLookahead = normalizeStabilizationLookahead(lookaheadFrames)
        val normalizedDefaultVideoCropZoom = currentCalibration.defaultVideoCropZoom
        val normalizedPositionLockCropZoom = if (positionLockEnabled) {
            positionLockCropZoom.takeIf { it.isFinite() }?.coerceIn(1f, 10f) ?: POSITION_LOCK_CROP_ZOOM
        } else {
            POSITION_LOCK_CROP_ZOOM
        }
        val sameConfig = activeSessions.isNotEmpty() &&
            nativeFrameWidth == frameWidth &&
            nativeFrameHeight == frameHeight &&
            nativeLookaheadFrames == normalizedLookahead &&
            nativePositionLockEnabled == positionLockEnabled &&
            kotlin.math.abs(nativeStrength - strength) <= 0.0001f &&
            kotlin.math.abs(nativeDefaultVideoCropZoom - normalizedDefaultVideoCropZoom) <= 0.0001f

        if (sameConfig) {
            if (positionLockEnabled &&
                kotlin.math.abs(nativePositionLockCropZoom - normalizedPositionLockCropZoom) > 0.0001f
            ) {
                if (!nativeEngine.updatePositionLockCropZoom(normalizedPositionLockCropZoom)) {
                    PLog.e(TAG, "MGC native engine rejected a crop-only Position Lock update")
                    return null
                }
                nativePositionLockCropZoom = normalizedPositionLockCropZoom
            }
            activeSessions[sessionId] = onFrameAvailable
            sessionResultCursors[sessionId] = resultSequence
            activeSessionCount = activeSessions.size
            return resultSequence
        }

        // During a physical-camera switch, the first YUV frame—not stale per-camera metadata—
        // determines the replacement input size. Keep sibling sessions alive until it arrives.
        if (activeSessions.isNotEmpty() && cameraReconfigurationPending &&
            nativeLookaheadFrames == normalizedLookahead &&
            nativePositionLockEnabled == positionLockEnabled &&
            kotlin.math.abs(nativeStrength - strength) <= 0.0001f &&
            kotlin.math.abs(nativeDefaultVideoCropZoom - normalizedDefaultVideoCropZoom) <= 0.0001f
        ) {
            if (positionLockEnabled &&
                kotlin.math.abs(nativePositionLockCropZoom - normalizedPositionLockCropZoom) > 0.0001f
            ) {
                nativePositionLockCropZoom = normalizedPositionLockCropZoom
                nativeEngine.updatePositionLockCropZoom(normalizedPositionLockCropZoom)
            }
            activeSessions[sessionId] = onFrameAvailable
            sessionResultCursors[sessionId] = resultSequence
            activeSessionCount = activeSessions.size
            PLog.i(
                TAG,
                "MGC EIS session joined during camera transition; waiting for actual YUV input " +
                    "size instead of resetting active sessions",
            )
            return resultSequence
        }

        if (activeSessions.isNotEmpty()) {
            PLog.i(
                TAG,
                "MGC EIS reconfiguring from ${nativeFrameWidth}x${nativeFrameHeight}@$nativeStrength,lookahead=$nativeLookaheadFrames,positionLock=$nativePositionLockEnabled " +
                    "to ${frameWidth}x${frameHeight}@$strength,lookahead=$normalizedLookahead,positionLock=$positionLockEnabled",
            )
            nativeEngine.stop()
            resetFeederLocked()
            nativeFrameWidth = 0
            nativeFrameHeight = 0
            nativeStrength = 0f
            nativeLookaheadFrames = DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD
            nativePositionLockEnabled = false
            nativePositionLockCropZoom = POSITION_LOCK_CROP_ZOOM
            nativeDefaultVideoCropZoom = DEFAULT_VIDEO_EIS_CROP_ZOOM
            activeSessions.clear()
            activeSessionCount = 0
        }

        val sensor = gyroSensor ?: return null
        if (!nativeEngine.start(
                width = frameWidth,
                height = frameHeight,
                frontFacing = currentCalibration.lensFacing ==
                    CameraCharacteristics.LENS_FACING_FRONT,
                strength = strength,
                lookaheadFrames = normalizedLookahead,
                positionLockEnabled = positionLockEnabled,
                positionLockCropZoom = normalizedPositionLockCropZoom,
                defaultVideoCropZoom = normalizedDefaultVideoCropZoom,
            )
        ) {
            return null
        }

        resetFeederLocked()
        nativeFrameWidth = frameWidth
        nativeFrameHeight = frameHeight
        nativeStrength = strength
        nativeLookaheadFrames = normalizedLookahead
        nativePositionLockEnabled = positionLockEnabled
        nativePositionLockCropZoom = normalizedPositionLockCropZoom
        nativeDefaultVideoCropZoom = normalizedDefaultVideoCropZoom
        if (sensorThread == null) {
            val thread = HandlerThread("Photon-MGC-EIS-Gyro").apply { start() }
            val registered = sensorManager.registerListener(
                sensorListener,
                sensor,
                SensorManager.SENSOR_DELAY_FASTEST,
                0,
                Handler(thread.looper),
            )
            if (!registered) {
                thread.quitSafely()
                nativeEngine.stop()
                nativeFrameWidth = 0
                nativeFrameHeight = 0
                nativeStrength = 0f
                nativeLookaheadFrames = DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD
                nativePositionLockEnabled = false
                nativePositionLockCropZoom = POSITION_LOCK_CROP_ZOOM
                nativeDefaultVideoCropZoom = DEFAULT_VIDEO_EIS_CROP_ZOOM
                PLog.e(TAG, "Unable to register MGC calibrated gyroscope stream")
                return null
            }
            sensorThread = thread
        }
        activeSessions[sessionId] = onFrameAvailable
        sessionResultCursors[sessionId] = resultSequence
        activeSessionCount = activeSessions.size
        PLog.i(TAG, "MGC htd feeder started with gyro=${sensor.name}")
        resultSequence
    }

    private fun release(sessionId: Long) {
        synchronized(lock) {
            if (!activeSessions.containsKey(sessionId)) return
            activeSessions.remove(sessionId)
            sessionResultCursors.remove(sessionId)
            pruneConsumedNativeResultsLocked()
            bufferedImages.values.forEach { it.pendingSessionIds.remove(sessionId) }
            closeFullyConsumedImagesLocked()
            activeSessionCount = activeSessions.size
            if (activeSessionCount > 0) return
            sensorManager.unregisterListener(sensorListener)
            sensorThread?.quitSafely()
            sensorThread = null
            nativeEngine.stop()
            nativeFrameWidth = 0
            nativeFrameHeight = 0
            nativeStrength = 0f
            nativeLookaheadFrames = DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD
            nativePositionLockEnabled = false
            nativePositionLockCropZoom = POSITION_LOCK_CROP_ZOOM
            nativeDefaultVideoCropZoom = DEFAULT_VIDEO_EIS_CROP_ZOOM
            resetFeederLocked()
            PLog.i(TAG, "MGC htd feeder stopped")
        }
    }

    /**
     * Clears frame/timestamp state without invalidating active Session objects or rewinding their
     * sequence cursors. Camera sensors can restart at a different timestamp origin after switching.
     */
    private fun clearFrameTimelineLocked(resetSequence: Boolean) {
        pendingGyroSamples.clear()
        frameMetadata.clear()
        frameBoundaries.clear()
        nativeResults.clear()
        bufferedImages.values.forEach(::retireBufferedImageLocked)
        bufferedImages.clear()
        gyroFeedBoundaryNs = 0L
        lastProcessedGyroTimestampNs = 0L
        lastOpticalCorrectionTimestampNs = 0L
        latestMetadataTimestampNs = 0L
        lastFrameBoundaryNs = 0L
        if (resetSequence) resultSequence = 0L
        boundaryCount = 0L
        nativeFrameAttemptCount = 0L
        captureResultCount = 0L
        // A sensor timestamp origin can reset on a lens switch. Preserve cumulative counters,
        // but restart timestamp-gap baselines for the new physical camera.
        diagnosticLastImageTimestampNs = 0L
        diagnosticLastCaptureTimestampNs = 0L
        consecutiveHalStabilizationConflictCount = 0
        rawGyroCallbackCount = 0L
        gyroSourceReady = false
        opticalCorrectionSourceActive = false
        dynamicLensIntrinsicsSourceActive = false
        lastLoggedBoundaryCount = -1L
        lastLoggedGateBoundaryCount = -1L
    }

    private fun resetFramePipelineForCameraSwitchLocked(currentCalibration: CameraCalibration?) {
        val previousWidth = nativeFrameWidth
        val previousHeight = nativeFrameHeight
        val previousStrength = nativeStrength
        val previousLookahead = nativeLookaheadFrames
        val previousPositionLockEnabled = nativePositionLockEnabled
        val previousPositionLockCropZoom = nativePositionLockCropZoom
        val previousDefaultVideoCropZoom = nativeDefaultVideoCropZoom
        val nextDefaultVideoCropZoom = currentCalibration?.defaultVideoCropZoom
            ?: previousDefaultVideoCropZoom
        nativeEngine.stop()
        clearFrameTimelineLocked(resetSequence = false)

        val canRestart = activeSessions.isNotEmpty() &&
            previousWidth > 0 && previousHeight > 0 &&
            previousStrength.isFinite() &&
            currentCalibration != null
        if (canRestart) {
            val restarted = nativeEngine.start(
                width = previousWidth,
                height = previousHeight,
                frontFacing = currentCalibration!!.lensFacing ==
                    CameraCharacteristics.LENS_FACING_FRONT,
                strength = previousStrength,
                lookaheadFrames = previousLookahead,
                positionLockEnabled = previousPositionLockEnabled,
                positionLockCropZoom = previousPositionLockCropZoom,
                defaultVideoCropZoom = nextDefaultVideoCropZoom,
            )
            nativeFrameWidth = if (restarted) previousWidth else 0
            nativeFrameHeight = if (restarted) previousHeight else 0
            if (!restarted) {
                PLog.e(TAG, "MGC native engine could not restart for camera switch")
            }
        } else {
            nativeFrameWidth = 0
            nativeFrameHeight = 0
        }
        // Keep the current session tuning so the first frame from a different-size sensor can
        // recreate the engine without tearing down other active preview/recording sessions.
        nativeStrength = previousStrength
        nativeLookaheadFrames = previousLookahead
        nativePositionLockEnabled = previousPositionLockEnabled
        nativePositionLockCropZoom = previousPositionLockCropZoom
        nativeDefaultVideoCropZoom = nextDefaultVideoCropZoom
        cameraReconfigurationPending = true
        PLog.i(
            TAG,
            "MGC camera pipeline reset: camera=${currentCalibration?.cameraId}, " +
                "activeSessions=${activeSessions.size}, input=${nativeFrameWidth}x${nativeFrameHeight}",
        )
    }

    private fun reconfigureNativeInputSizeLocked(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val currentCalibration = calibration ?: return false
        val strength = nativeStrength
        if (!strength.isFinite()) return false
        val lookahead = nativeLookaheadFrames
        nativeEngine.stop()
        clearFrameTimelineLocked(resetSequence = false)
        val restarted = nativeEngine.start(
            width = width,
            height = height,
            frontFacing = currentCalibration.lensFacing ==
                CameraCharacteristics.LENS_FACING_FRONT,
            strength = strength,
            lookaheadFrames = lookahead,
            positionLockEnabled = nativePositionLockEnabled,
            positionLockCropZoom = nativePositionLockCropZoom,
            defaultVideoCropZoom = currentCalibration.defaultVideoCropZoom,
        )
        nativeFrameWidth = if (restarted) width else 0
        nativeFrameHeight = if (restarted) height else 0
        nativeStrength = strength
        nativeLookaheadFrames = lookahead
        nativeDefaultVideoCropZoom = currentCalibration.defaultVideoCropZoom
        cameraReconfigurationPending = false
        return restarted
    }

    fun beginVideoDiagnostics() {
        synchronized(lock) {
            resetVideoDiagnosticsLocked()
        }
    }

    private fun resetVideoDiagnosticsLocked() {
        diagnosticImageFrames = 0L
        diagnosticCaptureResultFrames = 0L
        diagnosticBoundaryFrames = 0L
        diagnosticNativeProcessCount = 0L
        diagnosticImageTimestampGapEvents = 0L
        diagnosticImageEstimatedMissing = 0L
        diagnosticLastImageTimestampNs = 0L
        diagnosticCaptureTimestampGapEvents = 0L
        diagnosticCaptureEstimatedMissing = 0L
        diagnosticLastCaptureTimestampNs = 0L
        diagnosticCaptureFrameDurationCount = 0L
        diagnosticCaptureFrameDurationTotalNs = 0L
        diagnosticCaptureFrameDurationMinNs = Long.MAX_VALUE
        diagnosticCaptureFrameDurationMaxNs = 0L
        diagnosticCaptureExposureCount = 0L
        diagnosticCaptureExposureTotalNs = 0L
        diagnosticCaptureExposureMaxNs = 0L
        diagnosticRequestedAeFpsRange = "unavailable"
        diagnosticActualAeFpsRange = "unavailable"
        diagnosticMissingMetadata = 0L
        diagnosticNativePending = 0L
        diagnosticNativeStabilized = 0L
        diagnosticNativeDropped = 0L
        diagnosticNativeProcessTotalNs = 0L
        diagnosticNativeProcessMaxNs = 0L
        diagnosticImageQueueOverflow = 0L
        diagnosticResultImageMissing = 0L
        diagnosticResultQueueTrimmed = 0L
    }

    private fun resetFeederLocked() {
        clearFrameTimelineLocked(resetSequence = true)
        activeSessions.clear()
        sessionResultCursors.clear()
        cameraReconfigurationPending = false
    }
    private fun detectHalStabilizationConflictLocked(
        actualVideoMode: Int?,
        requestedOpticalMode: Int?,
        actualOpticalMode: Int?,
        opticalCorrectionAccepted: Boolean,
    ): Boolean {
        if (halStabilizationConflictDetected || activeSessionCount <= 0) {
            consecutiveHalStabilizationConflictCount = 0
            return false
        }
        val videoConflict = actualVideoMode != null &&
            actualVideoMode != CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        // OIS being active is not, by itself, a fatal EIS+ conflict. Many camera HALs
        // keep optical stabilization enabled on the main lens even after an OFF request,
        // and may omit OIS samples. EIS and OIS are commonly used together; shutting down
        // EIS+ merely because optical correction telemetry is missing causes the persistent
        // "EIS+ unavailable" loop on those devices. Only treat the HAL's *electronic/video*
        // stabilization being active as a fatal conflict, since that would stack two EIS
        // transforms and is the source of severe crop/jitter.
        if (!videoConflict) {
            consecutiveHalStabilizationConflictCount = 0
            return false
        }
        consecutiveHalStabilizationConflictCount += 1
        return consecutiveHalStabilizationConflictCount >=
            HAL_STABILIZATION_CONFLICT_CONFIRMATION_FRAME_COUNT
    }

    private fun disableEnhancedStabilizationLocked(
        requestedVideoMode: Int?,
        actualVideoMode: Int?,
        requestedOpticalMode: Int?,
        actualOpticalMode: Int?,
    ) {
        halStabilizationConflictDetected = true
        val frameReadyCallbacks = activeSessions.values.toList()
        PLog.e(
            TAG,
            "Disabling MGC EIS: Camera HAL stabilization conflicts with EIS+ for " +
                "$consecutiveHalStabilizationConflictCount consecutive results " +
                "(videoRequested=$requestedVideoMode, videoActual=$actualVideoMode, " +
                "opticalRequested=$requestedOpticalMode, opticalActual=$actualOpticalMode, " +
                "opticalCorrectionActive=$opticalCorrectionSourceActive, " +
                "dynamicIntrinsics=$dynamicLensIntrinsicsSourceActive)",
        )
        sensorManager.unregisterListener(sensorListener)
        sensorThread?.quitSafely()
        sensorThread = null
        nativeEngine.stop()
        nativeFrameWidth = 0
        nativeFrameHeight = 0
        nativeStrength = 0f
        nativeLookaheadFrames = DEFAULT_VIDEO_STABILIZATION_LOOKAHEAD
        activeSessionCount = 0
        resetFeederLocked()
        frameReadyCallbacks.forEach { callback ->
            try {
                callback?.invoke()
            } catch (error: RuntimeException) {
                PLog.w(TAG, "MGC fallback callback failed: ${error.message}")
            }
        }
        try {
            onEnhancedStabilizationUnavailable?.invoke()
        } catch (error: RuntimeException) {
            PLog.w(TAG, "MGC unavailable callback failed: ${error.message}")
        }
    }

    private fun onFrameBoundaryLocked(timestampNs: Long) {
        if (activeSessionCount <= 0 || timestampNs <= 0L ||
            timestampNs <= lastFrameBoundaryNs
        ) {
            return
        }
        lastFrameBoundaryNs = timestampNs
        boundaryCount += 1L
        diagnosticBoundaryFrames += 1L
        gyroFeedBoundaryNs = timestampNs
        val initialSourceTimestampNs = timestampNs - 1L
        if (lastProcessedGyroTimestampNs == 0L) {
            lastProcessedGyroTimestampNs = initialSourceTimestampNs
        }
        feedGyroThroughBoundaryLocked()
        frameBoundaries.add(timestampNs)
        drainFramesLocked(timestampNs)
    }

    private fun feedGyroThroughBoundaryLocked() {
        while (pendingGyroSamples.isNotEmpty()) {
            val sample = pendingGyroSamples.removeFirst()
            nativeEngine.processGyro(sample.x, sample.y, sample.z, sample.timestampNs)
            lastProcessedGyroTimestampNs = sample.timestampNs
        }
    }

    /** Literal control flow of htd.e(long), including its one-second dead-source escape. */
    private fun drainFramesLocked(currentBoundaryNs: Long) {
        if (currentBoundaryNs <= 0L || frameBoundaries.size <= 1) return
        val gyroDead = currentBoundaryNs >= lastProcessedGyroTimestampNs + SOURCE_DEAD_TIMEOUT_NS
        val opticalCorrectionDead = !opticalCorrectionSourceActive ||
            currentBoundaryNs >=
            lastOpticalCorrectionTimestampNs + SOURCE_DEAD_TIMEOUT_NS
        val metadataDead = currentBoundaryNs >= latestMetadataTimestampNs + SOURCE_DEAD_TIMEOUT_NS
        if ((boundaryCount <= 3L || boundaryCount % 15L == 0L) &&
            lastLoggedBoundaryCount != boundaryCount
        ) {
            lastLoggedBoundaryCount = boundaryCount
            PLog.i(
                TAG,
                "MGC feeder state: boundary#$boundaryCount=$currentBoundaryNs, " +
                    "queuedBoundaries=${frameBoundaries.size}, metadata=${frameMetadata.size}, " +
                    "pendingGyro=${pendingGyroSamples.size}, " +
                    "gyroLagMs=${timestampLagMs(currentBoundaryNs, lastProcessedGyroTimestampNs)}" +
                    "(dead=$gyroDead), " +
                    "opticalCorrectionLagMs=${timestampLagMs(currentBoundaryNs, lastOpticalCorrectionTimestampNs)}" +
                    "(dead=$opticalCorrectionDead,dynamic=$dynamicLensIntrinsicsSourceActive), " +
                    "metadataLagMs=${timestampLagMs(currentBoundaryNs, latestMetadataTimestampNs)}" +
                    "(dead=$metadataDead), attempts=$nativeFrameAttemptCount, " +
                    "results=$resultSequence",
            )
        }
        while (frameBoundaries.size > 1) {
            val nextBoundaryNs = frameBoundaries[1]
            if (!gyroDead && lastProcessedGyroTimestampNs < nextBoundaryNs) {
                logGateLocked("gyro", nextBoundaryNs)
                break
            }
            if (!opticalCorrectionDead && lastOpticalCorrectionTimestampNs < nextBoundaryNs) {
                logGateLocked("opticalCorrection", nextBoundaryNs)
                break
            }
            if (!metadataDead && latestMetadataTimestampNs < nextBoundaryNs) {
                logGateLocked("metadata", nextBoundaryNs)
                break
            }

            val frameTimestampNs = frameBoundaries.removeAt(0)
            val metadata = frameMetadata.remove(frameTimestampNs)
            val currentCalibration = calibration
            if (metadata == null) {
                diagnosticMissingMetadata += 1L
                val nearestMetadataTimestampNs = frameMetadata.keys.minByOrNull {
                    absoluteTimestampDifference(it, frameTimestampNs)
                }
                PLog.w(
                    TAG,
                    "MGC has no exact metadata for boundary=$frameTimestampNs; " +
                        "nearest=$nearestMetadataTimestampNs, " +
                        "deltaNs=${nearestMetadataTimestampNs?.minus(frameTimestampNs)}",
                )
                appendNativeResultLocked(
                    MgcEisNativeEngine.FrameResult.Dropped(frameTimestampNs),
                    activeArray = currentCalibration?.activeArray,
                    cropRegion = currentCalibration?.activeArray,
                )
                continue
            }
            val frameCalibration = currentCalibration ?: continue
            nativeFrameAttemptCount += 1L
            diagnosticNativeProcessCount += 1L
            if (nativeFrameAttemptCount <= 3L || nativeFrameAttemptCount % 30L == 0L) {
                PLog.i(
                    TAG,
                    "Calling MGC native processFrame #$nativeFrameAttemptCount for " +
                        "sensorTs=${metadata.timestampNs}",
                )
            }
            val nativeStartNs = SystemClock.elapsedRealtimeNanos()
            val result = nativeEngine.processFrame(
                MgcEisNativeEngine.FrameInput(
                    sensorTimestampNs = metadata.timestampNs,
                    exposureTimeNs = metadata.exposureTimeNs,
                    frameDurationNs = metadata.frameDurationNs,
                    rollingShutterSkewNs = metadata.rollingShutterSkewNs,
                    cropRegion = metadata.cropRegion,
                    activeArray = frameCalibration.activeArray,
                    preCorrectionActiveArray = frameCalibration.preCorrectionActiveArray,
                    nominalLensIntrinsics = frameCalibration.nominalLensIntrinsics,
                    physicalSensorWidthMm = frameCalibration.physicalSizeMm.width,
                    focalLengthMm = metadata.focalLengthMm,
                ),
            )
            val nativeDurationNs =
                (SystemClock.elapsedRealtimeNanos() - nativeStartNs).coerceAtLeast(0L)
            diagnosticNativeProcessTotalNs += nativeDurationNs
            diagnosticNativeProcessMaxNs = maxOf(diagnosticNativeProcessMaxNs, nativeDurationNs)
            if (result == null) {
                diagnosticNativePending += 1L
            }
            if (nativeFrameAttemptCount <= 3L || nativeFrameAttemptCount % 30L == 0L) {
                PLog.i(
                    TAG,
                    "MGC native processFrame #$nativeFrameAttemptCount returned " +
                        (result?.javaClass?.simpleName ?: "pending"),
                )
            }
            if (result != null) {
                appendNativeResultLocked(
                    result,
                    activeArray = frameCalibration.activeArray,
                    cropRegion = metadata.cropRegion,
                )
            }
        }
    }

    private fun logGateLocked(source: String, nextBoundaryNs: Long) {
        if ((boundaryCount <= 3L || boundaryCount % 15L == 0L) &&
            lastLoggedGateBoundaryCount != boundaryCount
        ) {
            lastLoggedGateBoundaryCount = boundaryCount
            PLog.i(TAG, "MGC feeder waiting for $source to cross nextBoundary=$nextBoundaryNs")
        }
    }

    private fun appendNativeResultLocked(
        result: MgcEisNativeEngine.FrameResult,
        activeArray: Rect? = null,
        cropRegion: Rect? = null,
    ) {
        when (result) {
            is MgcEisNativeEngine.FrameResult.Stabilized -> diagnosticNativeStabilized += 1L
            is MgcEisNativeEngine.FrameResult.Dropped -> diagnosticNativeDropped += 1L
        }
        resultSequence += 1L
        nativeResults.addLast(
            SequencedNativeResult(
                sequence = resultSequence,
                result = result,
                activeArray = activeArray?.let { Rect(it) },
                cropRegion = cropRegion?.let { Rect(it) },
            ),
        )
        // Reclaim history as soon as every registered consumer has advanced past it. Only
        // genuinely unconsumed backlog is allowed to reach the emergency queue-size cap.
        pruneConsumedNativeResultsLocked()
        while (nativeResults.size > MAX_RESULT_COUNT) {
            nativeResults.removeFirst()
            diagnosticResultQueueTrimmed += 1L
        }
        activeSessions.values.forEach { callback ->
            try {
                callback?.invoke()
            } catch (error: RuntimeException) {
                PLog.w(TAG, "MGC frame-ready callback failed: ${error.message}")
            }
        }
    }

    private fun nextNativeResult(afterSequence: Long, throughSequence: Long): SequencedNativeResult? =
        synchronized(lock) {
            nativeResults.firstOrNull { it.sequence > afterSequence && it.sequence <= throughSequence }
        }

    internal fun advanceSessionResultCursor(sessionId: Long, consumedSequence: Long) {
        synchronized(lock) {
            val previous = sessionResultCursors[sessionId] ?: return@synchronized
            if (consumedSequence > previous) {
                sessionResultCursors[sessionId] = consumedSequence
                pruneConsumedNativeResultsLocked()
            }
        }
    }

    /** Call only while holding [lock]. A slowest active consumer defines the retained history. */
    private fun pruneConsumedNativeResultsLocked() {
        val consumedThrough = minimumConsumedNativeResultSequence(sessionResultCursors.values)
            ?: return
        while (nativeResults.peekFirst()?.sequence?.let { it <= consumedThrough } == true) {
            nativeResults.removeFirst()
        }
    }

    private fun pendingNativeResultCount(afterSequence: Long): Int = synchronized(lock) {
        nativeResults.count { it.sequence > afterSequence }
    }

    private fun currentResultSequence(): Long = synchronized(lock) { resultSequence }

    internal fun resultSequenceSnapshot(): Long = currentResultSequence()

    private fun acquireImageForSession(
        sessionId: Long,
        timestampNs: Long,
    ): StabilizationImage? = synchronized(lock) {
        val buffered = bufferedImages[timestampNs] ?: return@synchronized null
        if (!buffered.pendingSessionIds.remove(sessionId)) return@synchronized null
        buffered.acquiredLeaseCount += 1
        StabilizationImage(
            timestampNs = timestampNs,
            width = buffered.width,
            height = buffered.height,
            image = buffered.image,
            onClose = { releaseImageLease(timestampNs, buffered) },
        )
    }

    private fun releaseImageLease(timestampNs: Long, buffered: BufferedStabilizationImage) {
        synchronized(lock) {
            // Keep the actual buffer alive across resets and duplicate timestamps. A lease
            // from an old session must never release a new buffer with the same timestamp.
            check(buffered.acquiredLeaseCount > 0)
            buffered.acquiredLeaseCount -= 1
            if (buffered.pendingSessionIds.isEmpty() && buffered.acquiredLeaseCount == 0) {
                bufferedImages.remove(timestampNs, buffered)
                buffered.closeImage()
            }
        }
    }

    private fun trimBufferedImagesLocked() {
        while (bufferedImages.size > MAX_BUFFERED_STABILIZATION_IMAGES) {
            val oldestEntry = bufferedImages.entries.firstOrNull {
                it.value.acquiredLeaseCount == 0
            } ?: return
            val oldestTimestamp = oldestEntry.key
            val oldest = bufferedImages.remove(oldestTimestamp) ?: continue
            oldest.closeImage()
            diagnosticImageQueueOverflow += 1L
            PLog.w(
                TAG,
                "MGC YUV queue overflow; dropping source image $oldestTimestamp " +
                    "before native result, queued=${bufferedImages.size}",
            )
        }
    }

    private fun closeFullyConsumedImagesLocked() {
        val iterator = bufferedImages.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val buffered = entry.value
            if (buffered.pendingSessionIds.isEmpty() && buffered.acquiredLeaseCount == 0) {
                iterator.remove()
                buffered.closeImage()
            }
        }
    }

    class Session internal constructor(
        private val coordinator: RealtimeStabilizationCoordinator,
        private val sessionId: Long,
        private val strength: Float,
        private val frameWidth: Int,
        private val frameHeight: Int,
        private val lookaheadFrames: Int,
        private val positionLockCropZoom: Float,
        private val useCase: StabilizationUseCase,
        private val onFrameAvailable: (() -> Unit)?,
    ) {
        @Volatile
        private var active = false
        private var lastConsumedSequence = 0L
        private var drainTargetSequence: Long? = null

        val isPoseSourceReady: Boolean
            get() = active && coordinator.isPoseSourceReady

        val isOperational: Boolean
            get() = active && coordinator.isSessionActive(sessionId)

        @Synchronized
        fun start(): Boolean {
            if (active && coordinator.isSessionActive(sessionId)) return true
            active = false
            lastConsumedSequence = 0L
            drainTargetSequence = null
            val startSequence = coordinator.acquire(
                sessionId = sessionId,
                onFrameAvailable = onFrameAvailable,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                strength = strength,
                lookaheadFrames = lookaheadFrames,
                positionLockEnabled = useCase == StabilizationUseCase.POSITION_LOCK,
                positionLockCropZoom = positionLockCropZoom,
            )
            active = startSequence != null
            // Registration and the result cursor are captured under the same coordinator lock:
            // no image can include this session and then have its result skipped by a start race.
            lastConsumedSequence = startSequence ?: 0L
            return active
        }

        @Synchronized
        fun stop() {
            if (!active) return
            active = false
            lastConsumedSequence = 0L
            drainTargetSequence = null
            coordinator.release(sessionId)
        }

        /** Snapshot the native result sequence plus its lookahead tail for a bounded stop/pause. */
        @Synchronized
        fun beginDrain(): Long? {
            if (!active || !isOperational) return null
            val target = stabilizationDrainTargetSequence(
                resultSequenceSnapshot = coordinator.resultSequenceSnapshot(),
                lookaheadFrames = lookaheadFrames,
            )
            drainTargetSequence = target
            return target
        }

        @Synchronized
        fun endDrain(targetSequence: Long? = null) {
            if (targetSequence == null || drainTargetSequence == targetSequence) {
                drainTargetSequence = null
            }
        }

        @Synchronized
        fun consumedResultSequence(): Long = lastConsumedSequence

        @Synchronized
        fun drainState(targetSequence: Long): String =
            "active=$active, operational=$isOperational, target=$targetSequence, " +
                "consumed=$lastConsumedSequence, pending=${coordinator.pendingNativeResultCount(lastConsumedSequence)}"

        @Synchronized
        fun dequeueFrame(): StabilizationFrame? =
            dequeueFrameThrough(drainTargetSequence ?: Long.MAX_VALUE)

        /** Photo preview presents the freshest pose; recording keeps the sequential API. */
        @Synchronized
        fun dequeueLatestFrame(): StabilizationFrame? {
            if (!active) return null
            // Bound the drain to a snapshot so a producing camera cannot keep this GL call busy.
            val throughSequence = drainTargetSequence ?: coordinator.currentResultSequence()
            var latest: StabilizationFrame? = null
            while (true) {
                val next = dequeueFrameThrough(throughSequence) ?: return latest
                if (next.transform == null && latest?.transform != null) {
                    next.image.close()
                } else {
                    latest?.image?.close()
                    latest = next
                }
            }
        }

        private fun dequeueFrameThrough(throughSequence: Long): StabilizationFrame? {
            if (!active) return null
            while (true) {
                val next = coordinator.nextNativeResult(lastConsumedSequence, throughSequence) ?: return null
                lastConsumedSequence = next.sequence
                coordinator.advanceSessionResultCursor(sessionId, lastConsumedSequence)
                val timestampNs = when (val result = next.result) {
                    is MgcEisNativeEngine.FrameResult.Stabilized -> result.sensorTimestampNs
                    is MgcEisNativeEngine.FrameResult.Dropped -> result.sensorTimestampNs
                }
                val image = coordinator.acquireImageForSession(sessionId, timestampNs)
                if (image == null) {
                    coordinator.recordDiagnosticResultImageMissing()
                    if (next.sequence <= 3L || next.sequence % 30L == 0L) {
                        PLog.i(
                            TAG,
                            "MGC session skipped unbuffered result sequence=${next.sequence}, " +
                                "timestamp=$timestampNs",
                        )
                    }
                    continue
                }
                if (next.sequence <= 3L || next.sequence % 30L == 0L) {
                    PLog.i(
                        TAG,
                        "MGC session matched result sequence=${next.sequence}, " +
                            "latest=${coordinator.currentResultSequence()}, " +
                            "timestamp=$timestampNs",
                    )
                }
                return when (val result = next.result) {
                    is MgcEisNativeEngine.FrameResult.Dropped ->
                        StabilizationFrame(
                            timestampNs = timestampNs,
                            transform = null,
                            image = image,
                            positionLock = useCase == StabilizationUseCase.POSITION_LOCK,
                            positionLockCropZoom = if (useCase == StabilizationUseCase.POSITION_LOCK) {
                                coordinator.currentPositionLockCropZoom()
                            } else {
                                POSITION_LOCK_CROP_ZOOM
                            },
                            sensorActiveArray = next.activeArray?.let { Rect(it) },
                            sensorCropRegion = next.cropRegion?.let { Rect(it) },
                        )
                    is MgcEisNativeEngine.FrameResult.Stabilized -> StabilizationFrame(
                        timestampNs = timestampNs,
                        transform = AlgorithmicStabilizationTransform(
                            timestampNs = timestampNs,
                            rowHomographies = result.rowHomographies,
                            cropRect = floatArrayOf(0f, 0f, 1f, 1f),
                            hasPoseCoverage = true,
                            appliedStrength = result.appliedStrength,
                            tripodMode = result.tripodMode,
                        ),
                        image = image,
                        positionLock = useCase == StabilizationUseCase.POSITION_LOCK,
                        positionLockCropZoom = if (useCase == StabilizationUseCase.POSITION_LOCK) {
                            coordinator.currentPositionLockCropZoom()
                        } else {
                            POSITION_LOCK_CROP_ZOOM
                        },
                        sensorActiveArray = next.activeArray?.let { Rect(it) },
                        sensorCropRegion = next.cropRegion?.let { Rect(it) },
                    )
                }
            }
        }

        /**
         * Number of native results not yet consumed by this session.
         *
         * GLSurfaceView collapses repeated requestRender() calls into one draw. The preview
         * renderer uses this cursor distance to request another draw for unconsumed results.
         * Recording consumes sequentially; photo preview drains to the latest available pose.
         */
        @Synchronized
        fun pendingResultCount(): Int = if (active) {
            coordinator.pendingNativeResultCount(lastConsumedSequence)
        } else {
            0
        }
    }

    internal fun recordDiagnosticResultImageMissing() {
        synchronized(lock) {
            diagnosticResultImageMissing += 1L
        }
    }

    fun videoDiagnosticsSnapshot(): String = synchronized(lock) {
        val nativeAverageMs = if (diagnosticNativeProcessCount <= 0L) 0.0 else
            diagnosticNativeProcessTotalNs.toDouble() / diagnosticNativeProcessCount / 1_000_000.0
        val captureFrameDurationAverageMs = if (diagnosticCaptureFrameDurationCount <= 0L) 0.0 else
            diagnosticCaptureFrameDurationTotalNs.toDouble() /
                diagnosticCaptureFrameDurationCount / 1_000_000.0
        val captureExposureAverageMs = if (diagnosticCaptureExposureCount <= 0L) 0.0 else
            diagnosticCaptureExposureTotalNs.toDouble() /
                diagnosticCaptureExposureCount / 1_000_000.0
        val captureFrameDurationMinMs = if (diagnosticCaptureFrameDurationCount <= 0L) 0.0 else
            diagnosticCaptureFrameDurationMinNs / 1_000_000.0
        listOf(
            "cameraSupported=" + isCurrentCameraSupported,
            "gyroReady=" + gyroSourceReady,
            "halStabilizationConflict=" + halStabilizationConflictDetected,
            "activeSessions=" + activeSessionCount,
            "inputSize=" + nativeFrameWidth + "x" + nativeFrameHeight,
            "lookaheadFrames=" + nativeLookaheadFrames,
            "captureResults=" + diagnosticCaptureResultFrames,
            "requestedAeFpsRange=" + diagnosticRequestedAeFpsRange,
            "actualAeFpsRange=" + diagnosticActualAeFpsRange,
            "captureFrameDurationSamples=" + diagnosticCaptureFrameDurationCount,
            "captureFrameDurationAverageMs=" + String.format(
                java.util.Locale.US, "%.3f", captureFrameDurationAverageMs
            ),
            "captureFrameDurationMinMs=" + String.format(
                java.util.Locale.US, "%.3f", captureFrameDurationMinMs
            ),
            "captureFrameDurationMaxMs=" + String.format(
                java.util.Locale.US, "%.3f", diagnosticCaptureFrameDurationMaxNs / 1_000_000.0
            ),
            "captureExposureSamples=" + diagnosticCaptureExposureCount,
            "captureExposureAverageMs=" + String.format(
                java.util.Locale.US, "%.3f", captureExposureAverageMs
            ),
            "captureExposureMaxMs=" + String.format(
                java.util.Locale.US, "%.3f", diagnosticCaptureExposureMaxNs / 1_000_000.0
            ),
            "imageFrames=" + diagnosticImageFrames,
            "boundaries=" + diagnosticBoundaryFrames,
            "nativeFrameAttempts=" + diagnosticNativeProcessCount,
            "nativePending=" + diagnosticNativePending,
            "nativeStabilized=" + diagnosticNativeStabilized,
            "eisDroppedResults=" + diagnosticNativeDropped,
            "missingMetadata=" + diagnosticMissingMetadata,
            "imageQueueOverflow=" + diagnosticImageQueueOverflow,
            "resultImageMissing=" + diagnosticResultImageMissing,
            "resultQueueTrimmed=" + diagnosticResultQueueTrimmed,
            "bufferedImagesNow=" + bufferedImages.size,
            "metadataQueueNow=" + frameMetadata.size,
            "nativeResultsQueuedNow=" + nativeResults.size,
            "pendingGyroNow=" + pendingGyroSamples.size,
            "imageTimestampGapEvents=" + diagnosticImageTimestampGapEvents,
            "imageEstimatedMissing=" + diagnosticImageEstimatedMissing,
            "captureTimestampGapEvents=" + diagnosticCaptureTimestampGapEvents,
            "captureEstimatedMissing=" + diagnosticCaptureEstimatedMissing,
            "nativeProcessAverageMs=" + String.format(java.util.Locale.US, "%.3f", nativeAverageMs),
            "nativeProcessMaxMs=" + String.format(
                java.util.Locale.US, "%.3f", diagnosticNativeProcessMaxNs / 1_000_000.0
            ),
            "gyroLagMs=" + timestampLagMs(lastFrameBoundaryNs, lastProcessedGyroTimestampNs),
            "metadataLagMs=" + timestampLagMs(lastFrameBoundaryNs, latestMetadataTimestampNs),
            "opticalCorrectionLagMs=" + timestampLagMs(lastFrameBoundaryNs, lastOpticalCorrectionTimestampNs),
        ).joinToString("\n")
    }

    private fun isSessionActive(sessionId: Long): Boolean = synchronized(lock) {
        !halStabilizationConflictDetected && activeSessions.containsKey(sessionId)
    }
}

private fun remapMgcGyro(
    x: Float,
    y: Float,
    z: Float,
    calibration: CameraCalibration?,
): Triple<Float, Float, Float> {
    calibration ?: return Triple(x, y, z)
    val orientation = Math.floorMod(calibration.sensorOrientationDegrees, 360)
    val frontFacing = calibration.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
    return when {
        (frontFacing && orientation == 90) || (!frontFacing && orientation == 270) ->
            Triple(-x, -y, z)
        frontFacing && orientation == 0 -> Triple(y, -x, z)
        else -> Triple(x, y, z)
    }
}

internal fun remapMgcGyroForTest(
    x: Double,
    y: Double,
    z: Double,
    sensorOrientationDegrees: Int,
    frontFacing: Boolean,
): Triple<Double, Double, Double> {
    val calibration = CameraCalibration(
        cameraId = "test",
        activeArray = Rect(0, 0, 1, 1),
        preCorrectionActiveArray = Rect(0, 0, 1, 1),
        physicalSizeMm = SizeF(1f, 1f),
        defaultVideoCropZoom = DEFAULT_VIDEO_EIS_CROP_ZOOM,
        nominalLensIntrinsics = null,
        lensFacing = if (frontFacing) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        },
        sensorOrientationDegrees = sensorOrientationDegrees,
        timestampSource = CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
        supportsOisSamples = false,
        supportsLensIntrinsicsSamples = false,
    )
    return remapMgcGyro(x.toFloat(), y.toFloat(), z.toFloat(), calibration).let {
        Triple(it.first.toDouble(), it.second.toDouble(), it.third.toDouble())
    }
}

private fun timestampLagMs(currentTimestampNs: Long, sourceTimestampNs: Long): String =
    if (sourceTimestampNs <= 0L) {
        "unset"
    } else {
        ((currentTimestampNs - sourceTimestampNs) / 1_000_000.0).toString()
    }

private fun absoluteTimestampDifference(first: Long, second: Long): Long =
    if (first >= second) first - second else second - first

private fun <K, V> trimOldest(map: LinkedHashMap<K, V>, maximumSize: Int) {
    while (map.size > maximumSize) {
        val oldest = map.keys.firstOrNull() ?: return
        map.remove(oldest)
    }
}
