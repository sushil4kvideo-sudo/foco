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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.IdentityHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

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
        private const val FRAGMENT_2D_SHADER = """
            #version 300 es
            precision highp float;
            in vec2 vTexCoord;
            uniform sampler2D uTexture;
            out vec4 outColor;
            void main() { outColor = texture(uTexture, vTexCoord); }
        """
        private const val FRAGMENT_OES_SHADER = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            in vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            out vec4 outColor;
            void main() { outColor = texture(uTexture, vTexCoord); }
        """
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
    private var uTexMatrix2d = -1
    private var uTexture2d = -1
    private var uTexMatrixOes = -1
    private var uTextureOes = -1
    @Volatile private var lastInputTimestampNs = 0L
    @Volatile private var lastTransformTimestampNs = 0L
    @Volatile private var renderedFrameCount = 0L
    @Volatile private var droppedFrameCount = 0L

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
        uTexMatrix2d = GLES30.glGetUniformLocation(program2d, "uTexMatrix")
        uTexture2d = GLES30.glGetUniformLocation(program2d, "uTexture")
        uTexMatrixOes = GLES30.glGetUniformLocation(programOes, "uTexMatrix")
        uTextureOes = GLES30.glGetUniformLocation(programOes, "uTexture")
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
        GLES30.glUniformMatrix4fv(
            if (textureTarget == GLES30.GL_TEXTURE_2D) uTexMatrix2d else uTexMatrixOes,
            1,
            false,
            matrix,
            0,
        )
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(textureTarget, textureId)
        GLES30.glUniform1i(if (textureTarget == GLES30.GL_TEXTURE_2D) uTexture2d else uTextureOes, 0)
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
