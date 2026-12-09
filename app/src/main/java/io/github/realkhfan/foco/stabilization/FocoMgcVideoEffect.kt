package io.github.realkhfan.foco.stabilization

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.ProcessingException
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import androidx.core.util.Consumer
import io.github.realkhfan.foco.lut.GlUtils
import io.github.realkhfan.foco.lut.MgcEisPresentationTransform
import io.github.realkhfan.foco.lut.MgcEisYuvRenderer
import io.github.realkhfan.foco.settings.VideoFilterPreset
import io.github.realkhfan.foco.settings.VideoLookParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.IdentityHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * CameraX video effect backed by Camera-pro's MGC profile-7 EIS+ engine.
 *
 * CameraX still owns its Recorder, audio path, muxer and file lifecycle. Its VIDEO_CAPTURE
 * SurfaceProcessor output is rendered from timestamp-matched YUV ImageAnalysis frames after
 * MGC's twelve-strip rolling-shutter mesh has been applied.
 */
class FocoMgcVideoEffect private constructor(
    private val processorDelegate: FocoMgcVideoSurfaceProcessor,
) : CameraEffect(
    CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE,
    Executor { it.run() },
    processorDelegate,
    Consumer { error -> Log.e("FocoMgcVideoEffect", "CameraX EIS+ effect failed", error) },
) {
    private val processor = processorDelegate

    constructor(
        coordinator: RealtimeStabilizationCoordinator,
        strength: Float,
        lookaheadFrames: Int,
    ) : this(FocoMgcVideoSurfaceProcessor(coordinator, strength, lookaheadFrames))

    fun prepareMgcInput(width: Int, height: Int): Boolean =
        processor.prepareMgcInput(width, height)

    /** Updates the same grade for preview and VIDEO_CAPTURE without rebinding CameraX. */
    fun setVideoLook(filter: VideoFilterPreset, params: VideoLookParams) =
        processor.setVideoLook(filter, params)

    fun releaseProcessor() {
        processor.release()
    }
}

/*
 * CameraEffect does not expose its processor as a public property. Keep the processor directly
 * in the effect instance and use this secondary constructor to retain a strongly typed handle.
 */
class FocoMgcVideoSurfaceProcessor(
    private val coordinator: RealtimeStabilizationCoordinator,
    private val stabilizationStrength: Float,
    private val stabilizationLookaheadFrames: Int,
) : SurfaceProcessor {
    companion object {
        private const val TAG = "FocoMgcVideoSP"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
        private val VERTICES = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f,
        )
        private const val VERTEX_SHADER = """
            #version 300 es
            in vec2 aPosition;
            in vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            out vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """
        private val FRAGMENT_2D_SHADER = buildGradeShader(
            sampler = "uniform sampler2D uTexture;",
            sample = "texture(uTexture, p).rgb",
        )
        private val FRAGMENT_OES_SHADER = buildGradeShader(
            sampler = "#extension GL_OES_EGL_image_external_essl3 : require\nuniform samplerExternalOES uTexture;",
            sample = "texture(uTexture, p).rgb",
        )

        private fun buildGradeShader(sampler: String, sample: String) = """
            #version 300 es
            $sampler
            precision highp float;
            in vec2 vTexCoord;
            uniform vec4 uGrade0; // exposure, tonality, saturation, contrast
            uniform vec4 uGrade1; // temperature, tint, highlights, shadows
            uniform vec4 uGrade2; // brightness, grain, clarity, sharpness
            uniform int uFilter;
            uniform vec2 uTexelSize;
            uniform float uGrainSeed;
            uniform float uGrainPixelScale;
            out vec4 outColor;

            vec3 sampleColor(vec2 p) { return ${sample}; }

            float getLuma(vec3 color) {
                return dot(color, vec3(0.2126, 0.7152, 0.0722));
            }

            vec3 srgbToLinear(vec3 color) {
                vec3 absoluteColor = abs(color);
                vec3 linearColor = mix(
                    absoluteColor / 12.92,
                    pow((absoluteColor + 0.055) / 1.055, vec3(2.4)),
                    step(vec3(0.04045), absoluteColor)
                );
                return sign(color) * linearColor;
            }

            vec3 linearToSrgb(vec3 linearColor) {
                vec3 absoluteColor = abs(linearColor);
                vec3 srgbColor = mix(
                    absoluteColor * 12.92,
                    1.055 * pow(absoluteColor, vec3(1.0 / 2.4)) - 0.055,
                    step(vec3(0.0031308), absoluteColor)
                );
                return sign(linearColor) * srgbColor;
            }

            vec3 applyExposureInLinearSpace(vec3 srgbColor, float exposureEv) {
                vec3 linearColor = srgbToLinear(max(srgbColor, vec3(0.0)));
                linearColor *= exp2(exposureEv);
                return linearToSrgb(linearColor);
            }

            vec3 applyContrastSCurve(vec3 color, float contrast) {
                float slope = clamp(contrast, 0.5, 1.5);
                if (abs(slope - 1.0) < 0.0001) return color;
                vec3 bounded = clamp(color, 0.0, 1.0);
                vec3 centered = bounded * 2.0 - 1.0;
                float slopeSquared = slope * slope;
                vec3 curved = 0.5 + 0.5 * slope * centered
                    * inversesqrt(vec3(1.0) + (slopeSquared - 1.0) * centered * centered);
                return curved + (color - bounded) / slopeSquared;
            }

            float clarityGaussianLuma(vec2 sampleUv, float radiusPixels) {
                vec2 offset = uTexelSize * radiusPixels;
                vec2 safeUv = clamp(sampleUv, vec2(0.001), vec2(0.999));
                float center = getLuma(max(sampleColor(safeUv), vec3(0.0)));
                float left = getLuma(max(sampleColor(clamp(safeUv - vec2(offset.x, 0.0), vec2(0.001), vec2(0.999))), vec3(0.0)));
                float right = getLuma(max(sampleColor(clamp(safeUv + vec2(offset.x, 0.0), vec2(0.001), vec2(0.999))), vec3(0.0)));
                float up = getLuma(max(sampleColor(clamp(safeUv + vec2(0.0, offset.y), vec2(0.001), vec2(0.999))), vec3(0.0)));
                float down = getLuma(max(sampleColor(clamp(safeUv - vec2(0.0, offset.y), vec2(0.001), vec2(0.999))), vec3(0.0)));
                return center * 0.5 + (left + right + up + down) * 0.125;
            }


            vec3 grainRandom3(vec3 c) {
                float pos = dot(c, vec3(17.0, 59.4, 15.0));
                pos = mod(pos, 1608.49543864);
                return fract(vec3(262144.0, 32768.0, 2097152.0) * sin(pos)) - 0.5;
            }

            float grainSimplex(vec3 p) {
                const float F3 = 1.0 / 3.0;
                const float G3 = 1.0 / 6.0;
                vec3 s = floor(p + dot(p, vec3(F3)));
                vec3 x = p - s + dot(s, vec3(G3));
                vec3 i1;
                vec3 i2;
                if (x.x >= x.y) {
                    if (x.y >= x.z) {
                        i1 = vec3(1.0, 0.0, 0.0); i2 = vec3(1.0, 1.0, 0.0);
                    } else if (x.x >= x.z) {
                        i1 = vec3(1.0, 0.0, 0.0); i2 = vec3(1.0, 0.0, 1.0);
                    } else {
                        i1 = vec3(0.0, 0.0, 1.0); i2 = vec3(1.0, 0.0, 1.0);
                    }
                } else {
                    if (x.y < x.z) {
                        i1 = vec3(0.0, 0.0, 1.0); i2 = vec3(0.0, 1.0, 1.0);
                    } else if (x.x < x.z) {
                        i1 = vec3(0.0, 1.0, 0.0); i2 = vec3(0.0, 1.0, 1.0);
                    } else {
                        i1 = vec3(0.0, 1.0, 0.0); i2 = vec3(1.0, 1.0, 0.0);
                    }
                }
                vec3 x1 = x - i1 + G3;
                vec3 x2 = x - i2 + 2.0 * G3;
                vec3 x3 = x - 1.0 + 3.0 * G3;
                vec4 w = max(
                    vec4(0.6) - vec4(dot(x, x), dot(x1, x1), dot(x2, x2), dot(x3, x3)),
                    0.0
                );
                vec4 w2 = w * w;
                vec4 w4 = w2 * w2;
                vec4 d = vec4(
                    dot(grainRandom3(s), x),
                    dot(grainRandom3(s + i1), x1),
                    dot(grainRandom3(s + i2), x2),
                    dot(grainRandom3(s + 1.0), x3)
                );
                return dot(d * w4, vec4(52.0));
            }

            vec3 grainSrgbToLinear(vec3 color) {
                vec3 safeColor = max(color, vec3(0.0));
                return mix(
                    safeColor / 12.92,
                    pow((safeColor + 0.055) / 1.055, vec3(2.4)),
                    step(vec3(0.04045), safeColor)
                );
            }

            vec3 grainLinearToSrgb(vec3 color) {
                vec3 safeColor = max(color, vec3(0.0));
                return mix(
                    safeColor * 12.92,
                    1.055 * pow(safeColor, vec3(1.0 / 2.4)) - 0.055,
                    step(vec3(0.0031308), safeColor)
                );
            }

            vec3 applyDensityFilmGrain(
                vec3 srgbColor,
                vec2 outputPixel,
                float amount,
                float frameSeed,
                float pixelScale
            ) {
                float normalizedAmount = clamp(amount, 0.0, 1.0);
                float grainAmount = pow(normalizedAmount, 0.58);
                vec3 linearColor = max(grainSrgbToLinear(srgbColor), vec3(1e-4));
                vec3 density = -log(linearColor) * 0.4342944819;
                vec3 densityMin = vec3(0.03);
                vec3 densityMax = vec3(2.23);
                vec3 development = clamp((density + densityMin) / densityMax, vec3(0.02), vec3(0.98));
                float effectivePixelSizeUm = mix(5.2, 1.8, grainAmount);
                vec3 particleScale = vec3(1.6, 1.6, 3.2);
                vec3 particles = (effectivePixelSizeUm * effectivePixelSizeUm) / (0.2 * particleScale);
                vec3 saturation = 1.0 - development * vec3(0.97, 0.99, 0.97);
                vec3 densityStd = densityMax * sqrt(
                    max(development * (1.0 - development) * saturation, vec3(0.001)) /
                    max(particles, vec3(1.0))
                );
                vec2 seedOffset = vec2(
                    fract(frameSeed * 0.754877666),
                    fract(frameSeed * 0.569840296)
                ) * 4096.0;
                float seedPlane = mod(frameSeed, 4096.0) * 0.03125;
                float grainSize = mix(0.5, 1.0, smoothstep(0.0, 0.5, normalizedAmount));
                vec2 grainPixel = outputPixel / (max(pixelScale, 0.25) * grainSize) + seedOffset;
                float lumaGrain = grainSimplex(vec3(grainPixel * 0.42, seedPlane));
                float sparseThreshold = 0.08 * (1.0 - smoothstep(0.0, 0.5, normalizedAmount));
                float grainCoverage = 1.0 - clamp(
                    sparseThreshold / max(abs(lumaGrain), 1e-4), 0.0, 1.0
                );
                float dyeR = grainSimplex(vec3(grainPixel * 0.12, seedPlane + 17.0));
                float dyeB = grainSimplex(vec3(grainPixel * 0.12, seedPlane + 43.0));
                vec3 dyeCloud = vec3(dyeR, (dyeR + dyeB) * 0.5, dyeB);
                float lumaDensityStd = dot(densityStd, vec3(0.333333));
                float positiveLuma = dot(linearColor, vec3(0.2126, 0.7152, 0.0722));
                float highlightMask = smoothstep(0.55, 0.92, positiveLuma);
                float highlightVisibility = mix(1.0, 0.32, highlightMask);
                vec3 densityNoise = vec3(lumaGrain * lumaDensityStd * 2.7);
                densityNoise += dyeCloud * densityStd * 0.22;
                densityNoise *= highlightVisibility * grainCoverage;
                const float grainStrengthScale = 0.7;
                density = max(
                    density + densityNoise * grainAmount * 1.5 * grainStrengthScale,
                    vec3(0.0)
                );
                return grainLinearToSrgb(exp(-density * 2.302585093));
            }

            void main() {
                vec2 uv = clamp(vTexCoord, vec2(0.001), vec2(0.999));
                vec3 source = sampleColor(uv);
                vec3 color = source;
                float luma = getLuma(color);

                // Swipe-selectable looks. Keep the unselected Original look a true pass-through.
                if (uFilter == 1) {
                    color = mix(vec3(luma), color, 1.05);
                    color = (color - 0.5) * 1.025 + 0.5;
                } else if (uFilter == 2) {
                    color = mix(vec3(luma), color, 1.22);
                    color = (color - 0.5) * 1.10 + 0.5;
                } else if (uFilter == 3) {
                    color += vec3(0.055, 0.018, -0.045);
                } else if (uFilter == 4) {
                    color += vec3(-0.035, 0.012, 0.060);
                } else if (uFilter == 5) {
                    color = mix(vec3(luma), color, 0.84);
                    color = (color - 0.5) * 1.10 + 0.5;
                    color += vec3(0.018, 0.012, -0.012) * (1.0 - luma);
                    color += vec3(0.035, 0.014, -0.012) * luma;
                } else if (uFilter == 6) {
                    color = mix(vec3(luma), color, 0.92);
                    color = color * 0.94 + 0.035;
                    color += vec3(0.025, 0.008, -0.018);
                } else if (uFilter == 7) {
                    color = vec3(luma);
                }

                // Camera Pro exposes EV and uses the same linear-light exposure operation.
                if (abs(uGrade0.x) > 0.001) {
                    color = applyExposureInLinearSpace(color, uGrade0.x);
                }

                float adjustedLuma = getLuma(color);
                float highlightMask = smoothstep(0.5, 1.0, adjustedLuma);
                float shadowMask = 1.0 - smoothstep(0.0, 0.5, adjustedLuma);
                float highlightFactor = uGrade1.z > 0.0
                    ? (1.0 + uGrade1.z * 0.7)
                    : (1.0 + uGrade1.z * 0.3);
                color = mix(color, color * highlightFactor, highlightMask);

                vec3 shadowTarget = uGrade1.w > 0.0
                    ? (mix(color, vec3(adjustedLuma), uGrade1.w * 0.2) + color * uGrade1.w * 0.5)
                    : (color * (1.0 + uGrade1.w * 0.5));
                color = mix(color, shadowTarget, shadowMask);

                // The UI stores neutral-centred contrast; Camera Pro's native curve is 0.5..1.5.
                color = applyContrastSCurve(color, 1.0 + uGrade0.w * 0.5);

                // Camera Pro's source ZIP has no endpoint LUT assets, so it generates this
                // same monotonic low-key/high-key fallback curve at runtime.
                float toneLuma = getLuma(max(color, vec3(0.0)));
                if (abs(uGrade0.y) > 0.001 && toneLuma > 0.00001) {
                    float toneExponent = uGrade0.y >= 0.0 ? 0.82 : 1.22;
                    float adjustedToneLuma = pow(toneLuma, toneExponent);
                    float toneGain = adjustedToneLuma / toneLuma;
                    color = mix(color, color * toneGain, abs(uGrade0.y));
                }

                color.r += uGrade1.x * 0.1;
                color.b -= uGrade1.x * 0.1;
                color.g -= uGrade1.y * 0.05;

                // Camera Pro's saturation range is 0..2 with 1.0 as its neutral value.
                float gray = getLuma(color);
                color = mix(vec3(gray), color, clamp(1.0 + uGrade0.z, 0.0, 2.0));

                // Clarity uses signed multi-scale local contrast with tonal protection.
                if (abs(uGrade2.z) > 0.001) {
                    float referenceLuma = getLuma(max(source, vec3(0.0)));
                    float fineLuma = clarityGaussianLuma(uv, 1.0);
                    float mediumLuma = clarityGaussianLuma(uv, 2.0);
                    float coarseLuma = clarityGaussianLuma(uv, 4.0);
                    float detail = (referenceLuma - fineLuma) * 0.12;
                    detail += (fineLuma - mediumLuma) * 0.56;
                    detail += (mediumLuma - coarseLuma) * 0.32;
                    float shadowProtection = smoothstep(0.02, 0.18, coarseLuma);
                    float highlightProtection = 1.0 - smoothstep(0.72, 0.98, coarseLuma);
                    float tonalWeight = shadowProtection * highlightProtection;
                    float signedGain = uGrade2.z * (uGrade2.z >= 0.0 ? 1.8 : 1.1);
                    float processedLuma = max(referenceLuma + detail * signedGain * tonalWeight, 0.0);
                    const float epsilon = 1.0 / 65535.0;
                    float factor = referenceLuma > 0.00002
                        ? clamp((processedLuma + epsilon) / (referenceLuma + epsilon), 0.25, 4.0)
                        : 1.0;
                    color *= factor;
                }

                // Camera Pro's signed high-frequency sharpening, with a small detail threshold.
                if (abs(uGrade2.w) > 0.0001) {
                    float inputLuma = getLuma(source);
                    float neighborsLuma = getLuma(sampleColor(clamp(uv + vec2(-uTexelSize.x, 0.0), vec2(0.001), vec2(0.999))));
                    neighborsLuma += getLuma(sampleColor(clamp(uv + vec2(uTexelSize.x, 0.0), vec2(0.001), vec2(0.999))));
                    neighborsLuma += getLuma(sampleColor(clamp(uv + vec2(0.0, -uTexelSize.y), vec2(0.001), vec2(0.999))));
                    neighborsLuma += getLuma(sampleColor(clamp(uv + vec2(0.0, uTexelSize.y), vec2(0.001), vec2(0.999))));
                    float delta = inputLuma - neighborsLuma * 0.25;
                    float detail = sign(delta) * max(abs(delta) - 0.005, 0.0);
                    float sharpeningStrength = uGrade2.w > 0.0 ? uGrade2.w * 2.0 : uGrade2.w;
                    color += vec3(detail * sharpeningStrength);
                }

                if (uGrade2.y > 0.001) {
                    float grainPixelScale = clamp(uGrainPixelScale, 0.5, 4.0);
                    color = applyDensityFilmGrain(
                        color,
                        gl_FragCoord.xy,
                        uGrade2.y,
                        uGrainSeed,
                        grainPixelScale
                    );
                }

                // Highlight-protected display gamma: lifts the midtones without flattening whites.
                if (uGrade2.x > 0.001) {
                    vec3 sourceRgb = clamp(color, 0.0, 1.0);
                    float sourceLuma = getLuma(sourceRgb);
                    float requestedGamma = mix(1.0, 0.38, clamp(uGrade2.x, 0.0, 1.0));
                    float highlightProtection = smoothstep(0.78, 0.995, sourceLuma);
                    float effectiveGamma = mix(requestedGamma, 1.0, highlightProtection * 0.88);
                    color = pow(sourceRgb, vec3(effectiveGamma));
                }

                outColor = vec4(clamp(color, 0.0, 1.0), 1.0);
            }
        """.trimIndent()

        private data class GradeUniforms(
            val matrix: Int, val texture: Int, val grade0: Int, val grade1: Int,
            val grade2: Int, val filter: Int, val texelSize: Int,
            val grainSeed: Int, val grainPixelScale: Int,
        )
    }

    private data class OutputTarget(
        val owner: SurfaceOutput,
        val surface: Surface,
        val eglSurface: EGLSurface,
        val size: Size,
    )

    private val thread = HandlerThread("foco-mgc-eis-gl").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { runnable ->
        if (!handler.post(runnable)) Log.w(TAG, "GL thread rejected a CameraX callback")
    }
    private val stopped = AtomicBoolean(false)
    private val outputs = IdentityHashMap<SurfaceOutput, OutputTarget>()
    private val yuvRenderer = MgcEisYuvRenderer(TAG)
    private val identityMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val textureMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val mgcEisPresentationTransform = MgcEisPresentationTransform()
    private var session: RealtimeStabilizationCoordinator.Session? = null
    private var inputTextureId = 0
    private var inputTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private var inputSize = Size(0, 0)
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program2d = 0
    private var programOes = 0
    private var vertexBufferId = 0
    private var uniforms2d: GradeUniforms? = null
    private var uniformsOes: GradeUniforms? = null
    private data class VideoLookState(val filter: VideoFilterPreset, val params: VideoLookParams)
    private val videoLook = AtomicReference(VideoLookState(VideoFilterPreset.ORIGINAL, VideoLookParams()))
    @Volatile private var lastInputTimestampNs = 0L
    @Volatile private var lastTransformTimestampNs = 0L
    @Volatile private var renderedFrameCount = 0L
    @Volatile private var droppedFrameCount = 0L

    fun setVideoLook(filter: VideoFilterPreset, params: VideoLookParams) {
        videoLook.set(VideoLookState(filter, params))
    }

    fun prepareMgcInput(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0 || stopped.get() || !coordinator.isCurrentCameraSupported) {
            return false
        }
        session?.stop()
        val next = coordinator.createSession(
            useCase = StabilizationUseCase.VIDEO,
            frameWidth = width,
            frameHeight = height,
            strength = stabilizationStrength.coerceIn(0f, 1f),
            lookaheadFrames = stabilizationLookaheadFrames.coerceIn(0, 10),
            onFrameAvailable = { executor.execute { drainStabilizedFrames() } },
        )
        val started = next.start()
        if (!started) {
            Log.e(TAG, "MGC EIS session could not start for ${width}x$height")
            return false
        }
        session = next
        Log.i(
            TAG,
            "MGC EIS+ active for ${width}x$height; " +
                "strength=${stabilizationStrength.coerceIn(0f, 1f)}, " +
                "lookahead=${stabilizationLookaheadFrames.coerceIn(0, 10)}",
        )
        executor.execute { drainStabilizedFrames() }
        return true
    }

    override fun onInputSurface(request: SurfaceRequest) {
        executor.execute {
            if (stopped.get()) {
                request.willNotProvideSurface()
                return@execute
            }
            try {
                ensureEgl()
                val resolution = request.resolution
                inputSize = resolution
                mgcEisPresentationTransform.reset()
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                inputTextureId = ids[0]
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTextureId)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                inputTexture = SurfaceTexture(inputTextureId).apply {
                    setDefaultBufferSize(resolution.width, resolution.height)
                    setOnFrameAvailableListener({ onCameraInputFrame() }, handler)
                }
                inputSurface = Surface(inputTexture)
                request.provideSurface(inputSurface!!, executor) { result ->
                    executor.execute {
                        Log.i(TAG, "CameraX input surface released result=${result.resultCode}")
                        inputTexture?.setOnFrameAvailableListener(null)
                        inputSurface?.release()
                        inputSurface = null
                        inputTexture?.release()
                        inputTexture = null
                        if (inputTextureId != 0) {
                            GLES30.glDeleteTextures(1, intArrayOf(inputTextureId), 0)
                            inputTextureId = 0
                        }
                    }
                }
                Log.i(TAG, "CameraX MGC input surface ready: ${resolution.width}x${resolution.height}")
            } catch (error: Throwable) {
                Log.e(TAG, "Unable to create CameraX MGC input surface", error)
                request.willNotProvideSurface()
            }
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        executor.execute {
            if (stopped.get()) {
                surfaceOutput.close()
                return@execute
            }
            try {
                ensureEgl()
                val surface = surfaceOutput.getSurface(executor) { event ->
                    executor.execute { releaseOutput(surfaceOutput, event.eventCode) }
                }
                val eglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay,
                    checkNotNull(eglConfig),
                    surface,
                    intArrayOf(EGL14.EGL_NONE),
                    0,
                )
                check(eglSurface != EGL14.EGL_NO_SURFACE) {
                    "eglCreateWindowSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
                }
                outputs[surfaceOutput] = OutputTarget(surfaceOutput, surface, eglSurface, surfaceOutput.size)
                Log.i(TAG, "CameraX output surface ready: ${surfaceOutput.size}")
                drainStabilizedFrames()
            } catch (error: Throwable) {
                Log.e(TAG, "Unable to create CameraX MGC output surface", error)
                surfaceOutput.close()
            }
        }
    }

    private fun releaseOutput(output: SurfaceOutput, code: Int) {
        val target = outputs.remove(output) ?: run {
            output.close()
            return
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && target.eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, target.eglSurface)
        }
        target.surface.release()
        output.close()
        Log.i(TAG, "CameraX MGC output released event=$code")
    }

    private fun onCameraInputFrame() {
        if (stopped.get()) return
        if (!makeCurrent(pbuffer)) return
        try {
            inputTexture?.updateTexImage()
            inputTexture?.getTransformMatrix(textureMatrix)
            if (mgcEisPresentationTransform.updateFromOes(textureMatrix)) {
                // Only copy the OES stream's rotation/reflection. The full OES matrix also
                // contains a Y-origin flip and producer crop that are invalid for this YUV 2D texture.
            } else {
                Log.w(TAG, "Unable to resolve OES orientation for the MGC YUV presentation transform")
            }
            lastInputTimestampNs = inputTexture?.timestamp ?: 0L
            if (session?.isOperational != true) {
                renderFallbackFrame()
            }
            // Do not drive the MGC feeder from SurfaceTexture timestamps. Only the YUV
            // ImageAnalysis + CaptureResult pair advances its timestamped native timeline.
        } catch (error: RuntimeException) {
            Log.w(TAG, "CameraX input frame was unavailable", error)
        }
    }

    private fun renderFallbackFrame() {
        val timestamp = lastInputTimestampNs
        if (timestamp <= 0L || inputTextureId == 0) return
        ensurePrograms()
        outputs.values.toList().forEach { target ->
            if (!makeCurrent(target.eglSurface)) return@forEach
            val matrix = FloatArray(16)
            target.owner.updateTransformMatrix(matrix, textureMatrix)
            drawTexture(
                program = programOes,
                textureTarget = GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                textureId = inputTextureId,
                matrix = matrix,
                size = target.size,
                timestampNs = timestamp,
            )
            EGLExt.eglPresentationTimeANDROID(eglDisplay, target.eglSurface, timestamp)
            if (EGL14.eglSwapBuffers(eglDisplay, target.eglSurface)) {
                renderedFrameCount += 1L
            } else {
                droppedFrameCount += 1L
            }
        }
    }

    private fun drainStabilizedFrames() {
        val activeSession = session ?: return
        if (stopped.get() || !activeSession.isOperational || outputs.isEmpty()) return
        if (!makeCurrent(pbuffer)) return
        while (true) {
            val frame = activeSession.dequeueFrame() ?: break
            val rendered = try {
                yuvRenderer.render(frame)
            } catch (error: Throwable) {
                Log.e(TAG, "MGC YUV mesh render failed at ${frame.timestampNs}", error)
                null
            } ?: run {
                droppedFrameCount += 1L
                continue
            }
            lastTransformTimestampNs = rendered.timestampNs
            outputs.values.toList().forEach { target ->
                if (!makeCurrent(target.eglSurface)) return@forEach
                val matrix = FloatArray(16)
                // MGC's mesh already reconstructs each rolling-shutter row. Use only the
                // orientation axes extracted from OES; do not reapply its Y-origin flip/crop.
                target.owner.updateTransformMatrix(
                    matrix,
                    if (mgcEisPresentationTransform.isCaptured) {
                        mgcEisPresentationTransform.matrix
                    } else {
                        identityMatrix
                    },
                )
                drawTexture(
                    program = program2d,
                    textureTarget = GLES30.GL_TEXTURE_2D,
                    textureId = rendered.textureId,
                    matrix = matrix,
                    size = target.size,
                    timestampNs = rendered.timestampNs,
                )
                EGLExt.eglPresentationTimeANDROID(eglDisplay, target.eglSurface, rendered.timestampNs)
                if (EGL14.eglSwapBuffers(eglDisplay, target.eglSurface)) {
                    renderedFrameCount += 1L
                } else {
                    droppedFrameCount += 1L
                    Log.w(TAG, "MGC output eglSwapBuffers failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                }
            }
        }
    }

    private fun ensureEgl() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (!makeCurrent(pbuffer)) error("Cannot make the MGC EGL pbuffer current")
            return
        }
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1))
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attributes, 0, configs, 0, configs.size, count, 0))
        check(count[0] > 0)
        eglConfig = configs[0]
        val contextAttributes = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            checkNotNull(eglConfig),
            EGL14.EGL_NO_CONTEXT,
            contextAttributes,
            0,
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT)
        pbuffer = EGL14.eglCreatePbufferSurface(
            eglDisplay,
            checkNotNull(eglConfig),
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
            0,
        )
        check(pbuffer != EGL14.EGL_NO_SURFACE)
        check(makeCurrent(pbuffer))
        ensurePrograms()
    }

    private fun makeCurrent(surface: EGLSurface): Boolean =
        eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT &&
            EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)

    private fun ensurePrograms() {
        if (program2d != 0 && programOes != 0) return
        val vertex = GlUtils.compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment2d = GlUtils.compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_2D_SHADER)
        val fragmentOes = GlUtils.compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_OES_SHADER)
        check(vertex != 0 && fragment2d != 0 && fragmentOes != 0) { "MGC presentation shader compilation failed" }
        program2d = GlUtils.linkProgram(vertex, fragment2d)
        programOes = GlUtils.linkProgram(vertex, fragmentOes)
        GLES30.glDeleteShader(vertex)
        GLES30.glDeleteShader(fragment2d)
        GLES30.glDeleteShader(fragmentOes)
        check(program2d != 0 && programOes != 0) { "MGC presentation shader linking failed" }
        fun uniforms(program: Int) = GradeUniforms(
            matrix = GLES30.glGetUniformLocation(program, "uTexMatrix"),
            texture = GLES30.glGetUniformLocation(program, "uTexture"),
            grade0 = GLES30.glGetUniformLocation(program, "uGrade0"),
            grade1 = GLES30.glGetUniformLocation(program, "uGrade1"),
            grade2 = GLES30.glGetUniformLocation(program, "uGrade2"),
            filter = GLES30.glGetUniformLocation(program, "uFilter"),
            texelSize = GLES30.glGetUniformLocation(program, "uTexelSize"),
            grainSeed = GLES30.glGetUniformLocation(program, "uGrainSeed"),
            grainPixelScale = GLES30.glGetUniformLocation(program, "uGrainPixelScale"),
        )
        uniforms2d = uniforms(program2d)
        uniformsOes = uniforms(programOes)
        val ids = IntArray(1)
        GLES30.glGenBuffers(1, ids, 0)
        vertexBufferId = ids[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBufferId)
        val data = ByteBuffer.allocateDirect(VERTICES.size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(VERTICES); position(0) }
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            VERTICES.size * Float.SIZE_BYTES,
            data,
            GLES30.GL_STATIC_DRAW,
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun drawTexture(
        program: Int,
        textureTarget: Int,
        textureId: Int,
        matrix: FloatArray,
        size: Size,
        timestampNs: Long,
    ) {
        ensurePrograms()
        GLES30.glViewport(0, 0, size.width, size.height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(program)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBufferId)
        val position = GLES30.glGetAttribLocation(program, "aPosition")
        val texCoord = GLES30.glGetAttribLocation(program, "aTexCoord")
        GLES30.glEnableVertexAttribArray(position)
        GLES30.glVertexAttribPointer(position, 2, GLES30.GL_FLOAT, false, 4 * Float.SIZE_BYTES, 0)
        GLES30.glEnableVertexAttribArray(texCoord)
        GLES30.glVertexAttribPointer(texCoord, 2, GLES30.GL_FLOAT, false, 4 * Float.SIZE_BYTES, 2 * Float.SIZE_BYTES)
        val gradeUniforms = if (textureTarget == GLES30.GL_TEXTURE_2D) uniforms2d else uniformsOes
        val uniforms = gradeUniforms ?: error("Video grade uniforms are unavailable")
        GLES30.glUniformMatrix4fv(uniforms.matrix, 1, false, matrix, 0)
        val look = videoLook.get()
        val p = look.params
        GLES30.glUniform4f(uniforms.grade0, p.exposure, p.tonality, p.saturation, p.contrast)
        GLES30.glUniform4f(uniforms.grade1, p.temperature, p.tint, p.highlights, p.shadows)
        GLES30.glUniform4f(uniforms.grade2, p.brightness, p.grain, p.clarity, p.sharpness)
        GLES30.glUniform1i(uniforms.filter, look.filter.ordinal)
        GLES30.glUniform2f(uniforms.texelSize, 1f / size.width.coerceAtLeast(1), 1f / size.height.coerceAtLeast(1))
        val grainSeed = if (timestampNs > 0L) ((timestampNs / 8_333_333L) % 4096L).toFloat() else 0f
        val grainPixelScale = (minOf(size.width, size.height).coerceAtLeast(1) / 1080f).coerceIn(0.5f, 4f)
        GLES30.glUniform1f(uniforms.grainSeed, grainSeed)
        GLES30.glUniform1f(uniforms.grainPixelScale, grainPixelScale)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(textureTarget, textureId)
        GLES30.glUniform1i(uniforms.texture, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindTexture(textureTarget, 0)
        GLES30.glDisableVertexAttribArray(position)
        GLES30.glDisableVertexAttribArray(texCoord)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glUseProgram(0)
    }

    fun diagnosticsSnapshot(): String =
        "active=${session?.isOperational == true}, inputTs=$lastInputTimestampNs, " +
            "lastMgcTs=$lastTransformTimestampNs, rendered=$renderedFrameCount, dropped=$droppedFrameCount"

    fun release() {
        if (!stopped.compareAndSet(false, true)) return
        val current = session
        session = null
        current?.stop()
        executor.execute {
            outputs.keys.toList().forEach { releaseOutput(it, SurfaceOutput.Event.EVENT_REQUEST_CLOSE) }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                makeCurrent(pbuffer)
                yuvRenderer.release()
                if (program2d != 0) GLES30.glDeleteProgram(program2d)
                if (programOes != 0) GLES30.glDeleteProgram(programOes)
                if (vertexBufferId != 0) GLES30.glDeleteBuffers(1, intArrayOf(vertexBufferId), 0)
                if (inputTextureId != 0) GLES30.glDeleteTextures(1, intArrayOf(inputTextureId), 0)
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbuffer)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT,
                )
                EGL14.eglTerminate(eglDisplay)
            }
            inputSurface?.release()
            inputSurface = null
            inputTexture?.release()
            inputTexture = null
            mgcEisPresentationTransform.reset()
            thread.quitSafely()
        }
    }

    private fun ensureRunning() {
        check(!stopped.get()) { "MGC processor is released" }
    }
}
