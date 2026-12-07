package com.reaream.app.streaming.gl

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.SurfaceRequest
import com.reaream.app.data.model.WidgetSettings
import com.reaream.app.streaming.WidgetRenderer
import com.reaream.app.streaming.ingest.encoderOrientationForSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * GPU-accelerated streaming pipeline:
 *   Camera (Preview SurfaceTexture OES) -> GL render -> MediaCodec Surface input
 *                                                -> Display SurfaceView
 *
 * In external source mode a video decoder (RTMP ingest) feeds its own input Surface
 * instead of CameraX: no rotation/mirroring is applied, frames are timestamped with the
 * render time, and [renderHeldFrame] keeps the output running while the source is silent.
 * Camera and decoder never share a Surface, so neither has to wait for the other to let go.
 *
 * All GL work runs on a dedicated HandlerThread.
 */
class GlStreamPipeline(
    private val widgetRenderer: WidgetRenderer,
    private val widgetSettingsRef: AtomicReference<WidgetSettings>,
) {
    private val glThread = HandlerThread("GlStreamPipeline").also { it.start() }
    private val glHandler = Handler(glThread.looper)

    /** Executor backed by the GL thread — pass to CameraX SurfaceProvider. */
    val glExecutor: Executor = Executor { command ->
        if (!released) {
            glHandler.post(command)
        }
    }

    private val eglCore = EglCore()
    private var offscreenSurface: EGLSurface? = null

    private var cameraInput: VideoInput? = null
    private var externalInput: VideoInput? = null

    // GL thread only: CameraX may hand the camera Surface to a new session only after the old one released it.
    private var cameraSurfaceInUse = false
    private var waitingCameraRequest: SurfaceRequest? = null

    // Encoder output EGL surface
    private var encoderEglSurface: EGLSurface? = null
    @Volatile var encW: Int = 0
    @Volatile var encH: Int = 0
    private val encoderTimeline = EncoderTimeline(REBASE_GAP_NS)

    // External (decoder) source state, GL thread only except the volatile flag
    @Volatile private var externalSource: Boolean = false
    private var externalFrameReceived = false
    private var lastExternalTimestampNs: Long = Long.MIN_VALUE

    // Display output EGL surface
    private var displayEglSurface: EGLSurface? = null
    @Volatile private var dispW: Int = 0
    @Volatile private var dispH: Int = 0
    @Volatile private var lastDisplayRenderTimestampNs: Long = Long.MIN_VALUE
    @Volatile private var displayFrameIntervalWhileEncodingNs: Long = DEFAULT_DISPLAY_FRAME_INTERVAL_WHILE_ENCODING_NS

    // Camera transform state
    @Volatile var cameraRotation: Int = 0
    @Volatile private var mirrorPreview: Boolean = false
    @Volatile var fallbackRotation: Int = 0

    // Shader programs
    private var cameraProgram: Int = 0
    private var overlayProgram: Int = 0
    private var overlayTexId: Int = 0
    private var overlayTexWidth: Int = 0
    private var overlayTexHeight: Int = 0

    // Camera shader locations
    private var camPosAttr = 0
    private var camTexAttr = 0
    private var camSamplerLoc = 0
    private var camTexMatLoc = 0
    private var camMvpLoc = 0

    // Overlay shader locations
    private var ovlPosAttr = 0
    private var ovlTexAttr = 0
    private var ovlSamplerLoc = 0

    // Reusable buffers
    private val texMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val positionBuf = ByteBuffer
        .allocateDirect(QUAD_POSITIONS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .also { it.put(QUAD_POSITIONS); it.position(0) }
    private val overlayTexBuf = ByteBuffer
        .allocateDirect(QUAD_TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .also { it.put(QUAD_TEX_COORDS); it.position(0) }
    private val cameraTexBuf = ByteBuffer
        .allocateDirect(QUAD_TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .also { it.put(QUAD_TEX_COORDS); it.position(0) }

    /** Called once when the first camera frame arrives AND encoder is not yet set up. */
    @Volatile var onFirstFrameReady: ((rotationDegrees: Int) -> Unit)? = null

    val framesRendered = AtomicInteger(0)
    val framesDropped = AtomicInteger(0)

    private var firstFrameCallbackFired = false
    private var pendingCameraSignals = 0
    private var pendingExternalSignals = 0
    private var renderPosted = false
    @Volatile private var released = false
    @Volatile private var initFailed = false

    init {
        try {
            runOnGlThreadSync("initGl") { initGlInternal() }
        } catch (e: Exception) {
            initFailed = true
            Log.e(TAG, "GL pipeline initialization failed", e)
        }
    }

    fun setFrontCamera(isFrontCamera: Boolean) {
        mirrorPreview = isFrontCamera
    }

    fun updateFallbackRotation(rotationDegrees: Int) {
        fallbackRotation = rotationDegrees
        if (cameraRotation == 0) {
            cameraRotation = rotationDegrees
        }
    }

    /**
     * Switches the input between CameraX and an external decoder. Output timestamps stay
     * monotonic across the switch so a running encoder is not disturbed.
     */
    fun setExternalSourceMode(enabled: Boolean) {
        if (released || initFailed) return
        glHandler.post {
            if (externalSource == enabled) return@post
            externalSource = enabled
            externalFrameReceived = false
            lastExternalTimestampNs = Long.MIN_VALUE
            encoderTimeline.requestRebase()
            // The decoder is gone once RTMP is no longer the source: its size must not orient the next one.
            if (!enabled) externalInput?.setSize(0, 0)
            Log.i(TAG, "External source mode: $enabled")
        }
    }

    val isExternalSourceMode: Boolean get() = externalSource

    /** Returns the input Surface for a decoder producing [width]x[height] frames. */
    fun prepareExternalSurface(width: Int, height: Int): Surface? {
        if (released || initFailed) return null
        val input = externalInput ?: return null
        input.setSize(width, height)
        input.surfaceTexture.setDefaultBufferSize(width, height)
        return input.surface
    }

    /** Updates the source size used for aspect-fit (the decoder's cropped output size). */
    fun updateSourceSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        externalInput?.setSize(width, height)
    }

    /**
     * External mode only: draws the last received picture (or a plain gray before the first one)
     * again with a fresh timestamp. Also lets the encoder start before the camera connects.
     */
    fun renderHeldFrame() {
        if (released || initFailed || !externalSource) return
        glHandler.post {
            if (released || renderPosted || !externalSource) return@post
            renderFrame(updateTexture = false)
        }
    }

    fun setDisplayPreviewFpsCapWhileEncoding(fps: Int) {
        displayFrameIntervalWhileEncodingNs = if (fps <= 0) {
            0L
        } else {
            NANOS_PER_SECOND / fps.toLong()
        }
        lastDisplayRenderTimestampNs = Long.MIN_VALUE
    }

    /** Sets the camera buffer size and returns the Surface the camera should write to. GL thread only. */
    private fun prepareCameraSurface(width: Int, height: Int): Surface? {
        if (released || initFailed) return null
        val input = cameraInput ?: return null
        input.setSize(width, height)
        input.surfaceTexture.setDefaultBufferSize(width, height)
        return input.surface
    }

    /**
     * Call from the CameraX SurfaceProvider on [glExecutor]. Gives [request] the camera input
     * Surface, waiting first until the previous camera session has released it.
     */
    fun provideCameraSurface(request: SurfaceRequest) {
        if (cameraSurfaceInUse) {
            waitingCameraRequest?.willNotProvideSurface()
            waitingCameraRequest = request
            return
        }
        val size = request.resolution
        val surface = prepareCameraSurface(size.width, size.height)
        if (surface == null) {
            request.willNotProvideSurface()
            return
        }
        cameraSurfaceInUse = true
        request.provideSurface(surface, glExecutor) { result ->
            Log.i(TAG, "Camera surface released: result=${result.resultCode}")
            cameraSurfaceInUse = false
            val next = waitingCameraRequest ?: return@provideSurface
            waitingCameraRequest = null
            provideCameraSurface(next)
        }
    }

    fun attachEncoderSurfaceSync(surface: Surface, width: Int, height: Int) {
        if (initFailed) return
        runOnGlThreadSync("attachEncoderSurface") {
            val offscreen = offscreenSurface
            if (encoderEglSurface != null && offscreen != null) {
                eglCore.makeCurrent(offscreen)
                eglCore.destroySurface(encoderEglSurface!!)
            }
            encoderEglSurface = eglCore.createWindowSurface(surface)
            encW = width
            encH = height
            encoderTimeline.reset()
            Log.i(TAG, "Encoder surface attached: ${width}x${height}")
        }
    }

    fun detachEncoderSurfaceSync() {
        if (initFailed) return
        runOnGlThreadSync("detachEncoderSurface") {
            val offscreen = offscreenSurface
            if (encoderEglSurface != null && offscreen != null) {
                eglCore.makeCurrent(offscreen)
                eglCore.destroySurface(encoderEglSurface!!)
                encoderEglSurface = null
            }
            encW = 0
            encH = 0
            encoderTimeline.reset()
            invalidateOverlayTexture()
            onFirstFrameReady = null
            firstFrameCallbackFired = false
            Log.i(TAG, "Encoder surface detached")
        }
    }

    fun attachDisplaySurface(surface: Surface, width: Int, height: Int) {
        if (released || initFailed) return
        glHandler.post {
            if (released) return@post
            destroyDisplaySurface()
            // surfaceDestroyed may already have run for this Surface by the time this task does.
            if (!surface.isValid) {
                Log.w(TAG, "Display surface no longer valid, not attached")
                return@post
            }
            try {
                displayEglSurface = eglCore.createWindowSurface(surface)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Display surface attach failed", e)
                return@post
            }
            dispW = width
            dispH = height
            lastDisplayRenderTimestampNs = Long.MIN_VALUE
            Log.i(TAG, "Display surface attached: ${width}x${height}")
        }
    }

    /** Returns once the GL thread has stopped drawing to the display Surface, so the caller may let it be destroyed. */
    fun detachDisplaySurface() {
        if (released || initFailed) return
        try {
            runOnGlThreadSync("detachDisplaySurface") { destroyDisplaySurface() }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Display surface detach failed", e)
        }
    }

    private fun destroyDisplaySurface() {
        val display = displayEglSurface ?: return
        displayEglSurface = null
        dispW = 0
        dispH = 0
        lastDisplayRenderTimestampNs = Long.MIN_VALUE
        try {
            offscreenSurface?.let { eglCore.makeCurrent(it) }
            eglCore.destroySurface(display)
            Log.i(TAG, "Display surface detached")
        } catch (e: RuntimeException) {
            Log.w(TAG, "Display surface destroy failed", e)
        }
    }

    fun release() {
        if (released) return
        released = true
        if (initFailed) {
            glThread.quitSafely()
            try {
                glThread.join(1000)
            } catch (_: InterruptedException) {
            }
            return
        }
        runOnGlThreadSync("releaseGl") {
            waitingCameraRequest?.willNotProvideSurface()
            waitingCameraRequest = null
            cameraInput?.release()
            cameraInput = null
            externalInput?.release()
            externalInput = null

            val offscreen = offscreenSurface
            if (encoderEglSurface != null && offscreen != null) {
                eglCore.makeCurrent(offscreen)
                eglCore.destroySurface(encoderEglSurface!!)
                encoderEglSurface = null
            }
            if (displayEglSurface != null && offscreen != null) {
                eglCore.makeCurrent(offscreen)
                eglCore.destroySurface(displayEglSurface!!)
                displayEglSurface = null
            }
            if (offscreen != null) {
                eglCore.destroySurface(offscreen)
                offscreenSurface = null
            }

            if (overlayTexId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(overlayTexId), 0)
                overlayTexId = 0
            }
            invalidateOverlayTexture()
            if (cameraProgram != 0) {
                GLES20.glDeleteProgram(cameraProgram)
                cameraProgram = 0
            }
            if (overlayProgram != 0) {
                GLES20.glDeleteProgram(overlayProgram)
                overlayProgram = 0
            }

            eglCore.release()
            Log.i(TAG, "GL pipeline released")
        }
        glThread.quitSafely()
        try {
            glThread.join(1000)
        } catch (_: InterruptedException) {
        }
    }

    private fun initGlInternal() {
        eglCore.init()
        offscreenSurface = eglCore.createOffscreenSurface()
        eglCore.makeCurrent(offscreenSurface ?: error("Failed to create offscreen surface"))

        val texIds = IntArray(3)
        GLES20.glGenTextures(3, texIds, 0)
        overlayTexId = texIds[2]

        for (oesId in texIds.copyOfRange(0, 2)) {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        cameraProgram = createProgram(CAMERA_VERT, CAMERA_FRAG)
        camPosAttr = GLES20.glGetAttribLocation(cameraProgram, "aPosition")
        camTexAttr = GLES20.glGetAttribLocation(cameraProgram, "aTexCoord")
        camSamplerLoc = GLES20.glGetUniformLocation(cameraProgram, "uTexture")
        camTexMatLoc = GLES20.glGetUniformLocation(cameraProgram, "uTexMatrix")
        camMvpLoc = GLES20.glGetUniformLocation(cameraProgram, "uMVP")

        overlayProgram = createProgram(OVERLAY_VERT, OVERLAY_FRAG)
        ovlPosAttr = GLES20.glGetAttribLocation(overlayProgram, "aPosition")
        ovlTexAttr = GLES20.glGetAttribLocation(overlayProgram, "aTexCoord")
        ovlSamplerLoc = GLES20.glGetUniformLocation(overlayProgram, "uTexture")

        cameraInput = createInput(texIds[0], external = false)
        externalInput = createInput(texIds[1], external = true)

        Log.i(TAG, "GL pipeline initialized")
    }

    private fun createInput(texId: Int, external: Boolean): VideoInput {
        val st = SurfaceTexture(texId)
        val input = VideoInput(texId, st)
        st.setOnFrameAvailableListener({ onFrameAvailable(input, external) }, glHandler)
        return input
    }

    private fun onFrameAvailable(input: VideoInput, fromExternal: Boolean) {
        if (released) return
        if (fromExternal != externalSource) {
            discardFrame(input)
            return
        }
        if (fromExternal) pendingExternalSignals++ else pendingCameraSignals++
        if (renderPosted) return
        renderPosted = true
        glHandler.post {
            renderPosted = false
            val external = externalSource
            // Frames of the input not drawn now arrived before a source switch.
            val stale = if (external) pendingCameraSignals else pendingExternalSignals
            val current = if (external) pendingExternalSignals else pendingCameraSignals
            pendingCameraSignals = 0
            pendingExternalSignals = 0
            if (released) return@post
            if (stale > 0) (if (external) cameraInput else externalInput)?.let(::discardFrame)
            if (current == 0) return@post
            if (current > 1) framesDropped.addAndGet(current - 1)
            renderFrame()
        }
    }

    /** Takes the frame off an input nobody draws, so its producer does not stall on a full queue. */
    private fun discardFrame(input: VideoInput) {
        try {
            input.surfaceTexture.updateTexImage()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Discarding a frame failed", e)
        }
    }

    private fun renderFrame(updateTexture: Boolean = true) {
        val external = externalSource
        val input = (if (external) externalInput else cameraInput) ?: return
        val st = input.surfaceTexture
        val hasEncoder = encoderEglSurface != null
        val hasDisplay = displayEglSurface != null

        if (updateTexture) {
            st.updateTexImage()
            if (external) externalFrameReceived = true
        }

        // Fire before the no-surface check: the encoder must be able to start while no
        // preview is attached (stream started before the screen shows, or in the background).
        val rotation = if (external) 0 else cameraRotation
        if (!hasEncoder && !firstFrameCallbackFired) {
            val callback = onFirstFrameReady
            if (callback != null) {
                firstFrameCallbackFired = true
                callback(if (external) encoderOrientationForSource(input.width, input.height) else rotation)
            }
        }
        if (!hasEncoder && !hasDisplay) return

        st.getTransformMatrix(texMatrix)
        val drawSource = !external || externalFrameReceived

        val overlay: Bitmap? = if (hasEncoder && encW > 0 && encH > 0) {
            widgetRenderer.renderOverlayBitmap(encW, encH, widgetSettingsRef.get())
        } else {
            null
        }
        val frameTimestampNs = if (external) nextExternalTimestampNs() else st.timestamp

        if (hasEncoder && encW > 0 && encH > 0) {
            val encoderSurface = encoderEglSurface ?: return
            eglCore.makeCurrent(encoderSurface)
            if (overlay == null) invalidateOverlayTexture() else uploadOverlay(overlay)
            drawScene(input, texMatrix, overlay != null, encW, encH, rotation, mirror = false, drawSource)
            val presentationNs = encoderTimeline.presentationTimeNs(frameTimestampNs, System.nanoTime())
            val eglDisplay = eglCore.eglDisplay ?: return
            EGLExt.eglPresentationTimeANDROID(
                eglDisplay,
                encoderSurface,
                presentationNs,
            )
            if (eglCore.swapBuffers(encoderSurface)) {
                framesRendered.incrementAndGet()
            } else {
                framesDropped.incrementAndGet()
            }
        }

        val shouldRenderDisplay = hasDisplay && dispW > 0 && dispH > 0 && shouldRenderDisplayFrame(
            frameTimestampNs = frameTimestampNs,
            hasEncoder = hasEncoder,
            lastDisplayRenderTimestampNs = lastDisplayRenderTimestampNs,
            displayFrameIntervalNs = displayFrameIntervalWhileEncodingNs,
        )

        val displaySurface = displayEglSurface
        if (shouldRenderDisplay && displaySurface != null) {
            try {
                eglCore.makeCurrent(displaySurface)
                drawScene(
                    input,
                    texMatrix,
                    drawOverlay = false,
                    viewWidth = dispW,
                    viewHeight = dispH,
                    rotationDegrees = rotation,
                    mirror = mirrorPreview && !external,
                    drawSource = drawSource,
                )
                if (!eglCore.swapBuffers(displaySurface)) {
                    framesDropped.incrementAndGet()
                } else {
                    lastDisplayRenderTimestampNs = frameTimestampNs
                }
            } catch (e: RuntimeException) {
                // The preview's Surface can go away under us; the stream must keep running without it.
                Log.w(TAG, "Display render failed, dropping the preview surface", e)
                destroyDisplaySurface()
            }
        }

        val offscreen = offscreenSurface
        if (offscreen != null) {
            eglCore.makeCurrent(offscreen)
        }
    }

    private fun drawScene(
        input: VideoInput,
        texTransform: FloatArray,
        drawOverlay: Boolean,
        viewWidth: Int,
        viewHeight: Int,
        rotationDegrees: Int,
        mirror: Boolean,
        drawSource: Boolean = true,
    ) {
        buildMvpMatrix(mvpMatrix, input.width, input.height, viewWidth, viewHeight, rotationDegrees)
        updateCameraTexCoords(cameraTexBuf, rotationDegrees, mirror)

        GLES20.glViewport(0, 0, viewWidth, viewHeight)
        if (drawSource) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
        } else {
            // Not black: the widgets' translucent black backgrounds must stay visible with no picture.
            GLES20.glClearColor(NO_PICTURE_RED, NO_PICTURE_GREEN, NO_PICTURE_BLUE, 1f)
        }
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        if (drawSource) drawSourceQuad(input.texId, texTransform)

        if (drawOverlay) {
            GLES20.glUseProgram(overlayProgram)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
            GLES20.glUniform1i(ovlSamplerLoc, 0)

            positionBuf.position(0)
            GLES20.glVertexAttribPointer(ovlPosAttr, 2, GLES20.GL_FLOAT, false, 0, positionBuf)
            GLES20.glEnableVertexAttribArray(ovlPosAttr)
            overlayTexBuf.position(0)
            GLES20.glVertexAttribPointer(ovlTexAttr, 2, GLES20.GL_FLOAT, false, 0, overlayTexBuf)
            GLES20.glEnableVertexAttribArray(ovlTexAttr)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisable(GLES20.GL_BLEND)
        }
    }

    private fun drawSourceQuad(texId: Int, texTransform: FloatArray) {
        GLES20.glUseProgram(cameraProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(camSamplerLoc, 0)
        GLES20.glUniformMatrix4fv(camTexMatLoc, 1, false, texTransform, 0)
        GLES20.glUniformMatrix4fv(camMvpLoc, 1, false, mvpMatrix, 0)

        positionBuf.position(0)
        GLES20.glVertexAttribPointer(camPosAttr, 2, GLES20.GL_FLOAT, false, 0, positionBuf)
        GLES20.glEnableVertexAttribArray(camPosAttr)
        cameraTexBuf.position(0)
        GLES20.glVertexAttribPointer(camTexAttr, 2, GLES20.GL_FLOAT, false, 0, cameraTexBuf)
        GLES20.glEnableVertexAttribArray(camTexAttr)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Sends the overlay to its texture: the whole bitmap when the texture is new, else only the regions that changed. */
    private fun uploadOverlay(overlay: Bitmap) {
        val upload = widgetRenderer.takeOverlayUpload()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
        if (upload.full || overlayTexWidth != overlay.width || overlayTexHeight != overlay.height) {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlay, 0)
            overlayTexWidth = overlay.width
            overlayTexHeight = overlay.height
            return
        }
        for (rect in upload.rects) {
            val patch = Bitmap.createBitmap(overlay, rect.left, rect.top, rect.width, rect.height)
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, rect.left, rect.top, patch)
            if (patch !== overlay) patch.recycle()
        }
    }

    private fun invalidateOverlayTexture() {
        overlayTexWidth = 0
        overlayTexHeight = 0
    }

    private fun nextExternalTimestampNs(): Long {
        val now = System.nanoTime()
        val timestamp = if (lastExternalTimestampNs != Long.MIN_VALUE && now <= lastExternalTimestampNs) {
            lastExternalTimestampNs + 1
        } else {
            now
        }
        lastExternalTimestampNs = timestamp
        return timestamp
    }

    private fun buildMvpMatrix(
        outMatrix: FloatArray,
        sourceWidth: Int,
        sourceHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        rotationDegrees: Int,
    ) {
        val srcW = sourceWidth.coerceAtLeast(1)
        val srcH = sourceHeight.coerceAtLeast(1)
        val rotatedSrcW = if (rotationDegrees % 180 == 0) srcW else srcH
        val rotatedSrcH = if (rotationDegrees % 180 == 0) srcH else srcW
        val srcAspect = rotatedSrcW.toFloat() / rotatedSrcH.coerceAtLeast(1)
        val dstAspect = viewWidth.toFloat() / viewHeight.coerceAtLeast(1)

        var scaleX = 1f
        var scaleY = 1f
        if (srcAspect > dstAspect) {
            scaleX = srcAspect / dstAspect
        } else {
            scaleY = dstAspect / srcAspect
        }

        Matrix.setIdentityM(outMatrix, 0)
        Matrix.scaleM(outMatrix, 0, scaleX, scaleY, 1f)
    }

    private fun updateCameraTexCoords(buffer: FloatBuffer, rotationDegrees: Int, mirror: Boolean) {
        val coords = QUAD_TEX_COORDS

        buffer.position(0)
        if (mirror) {
            val mirrored = FloatArray(coords.size)
            for (index in coords.indices step 2) {
                mirrored[index] = 1f - coords[index]
                mirrored[index + 1] = coords[index + 1]
            }
            buffer.put(mirrored)
        } else {
            buffer.put(coords)
        }
        buffer.position(0)
    }

    private fun runOnGlThreadSync(description: String, block: () -> Unit) {
        if (Thread.currentThread() == glThread) {
            block()
            return
        }
        if (!glThread.isAlive) return

        val latch = CountDownLatch(1)
        var failure: Throwable? = null
        glHandler.post {
            try {
                block()
            } catch (t: Throwable) {
                failure = t
            } finally {
                latch.countDown()
            }
        }

        if (!latch.await(3, TimeUnit.SECONDS)) {
            throw IllegalStateException("Timed out waiting for GL operation: $description")
        }
        failure?.let { throw IllegalStateException("GL operation failed: $description", it) }
    }

    private fun createProgram(vert: String, frag: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vert)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, frag)
        return GLES20.glCreateProgram().also { program ->
            GLES20.glAttachShader(program, vs)
            GLES20.glAttachShader(program, fs)
            GLES20.glLinkProgram(program)
            val status = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) {
                "Program link error: ${GLES20.glGetProgramInfoLog(program)}"
            }
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            "Shader compile error (type=$type): ${GLES20.glGetShaderInfoLog(shader)}"
        }
        return shader
    }

    companion object {
        private const val TAG = "GlStreamPipeline"
        private const val DISPLAY_FPS_WHILE_ENCODING = 30
        private const val NANOS_PER_SECOND = 1_000_000_000L
        private const val NO_PICTURE_RED = 0.29f
        private const val NO_PICTURE_GREEN = 0.31f
        private const val NO_PICTURE_BLUE = 0.38f
        private const val REBASE_GAP_NS = 33_000_000L
        internal const val DEFAULT_DISPLAY_FRAME_INTERVAL_WHILE_ENCODING_NS =
            NANOS_PER_SECOND / DISPLAY_FPS_WHILE_ENCODING

        private val QUAD_POSITIONS = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f,
        )

        private val QUAD_TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
        )

        private const val CAMERA_VERT = """
            uniform mat4 uMVP;
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMVP * aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val CAMERA_FRAG = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        private const val OVERLAY_VERT = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = vec2(aTexCoord.x, 1.0 - aTexCoord.y);
            }
        """

        private const val OVERLAY_FRAG = """
            precision mediump float;
            uniform sampler2D uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}

/** One producer's input: its own OES texture, SurfaceTexture and Surface, and the frame size it delivers. */
private class VideoInput(val texId: Int, val surfaceTexture: SurfaceTexture) {
    val surface = Surface(surfaceTexture)
    @Volatile var width: Int = 0
        private set
    @Volatile var height: Int = 0
        private set

    fun setSize(width: Int, height: Int) {
        this.width = width
        this.height = height
    }

    /** GL thread, with the context current. */
    fun release() {
        surfaceTexture.release()
        surface.release()
        GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
    }
}

internal fun shouldRenderDisplayFrame(
    frameTimestampNs: Long,
    hasEncoder: Boolean,
    lastDisplayRenderTimestampNs: Long,
    displayFrameIntervalNs: Long,
): Boolean {
    if (!hasEncoder) return true
    if (displayFrameIntervalNs <= 0L) return true
    if (lastDisplayRenderTimestampNs == Long.MIN_VALUE) return true
    return frameTimestampNs - lastDisplayRenderTimestampNs >=
        displayFrameIntervalNs
}
