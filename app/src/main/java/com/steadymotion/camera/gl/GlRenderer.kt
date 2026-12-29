package com.steadymotion.camera.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.SurfaceHolder
import com.steadymotion.camera.R
import com.steadymotion.camera.stab.Stabilizer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Owns the entire GL pipeline on a dedicated thread:
 *
 *   camera (SurfaceTexture, OES) -> [pass 1: rotate/level/crop] -> FBO A
 *                                -> [pass 2: colour + 3D LUT]   -> screen
 *                                                              -> video encoder
 *
 * Photos bypass pass 1: the still YUV frame is converted to RGBA off-thread,
 * uploaded as a normal texture and drawn once through the pass-2 shader at
 * full capture resolution, then read back.
 *
 * Exactly two draw calls per preview frame at 1080p-class resolution -
 * comfortably inside the Adreno 810 budget even at 60 fps with a LUT active.
 */
class GlRenderer(
    private val context: Context,
    private val surfaceHolder: SurfaceHolder,
    private val lutProcessor: LutProcessor,
    private val stabilizer: Stabilizer
) : SurfaceTexture.OnFrameAvailableListener {

    interface Listener {
        /** Camera-consumable SurfaceTexture ready (called on GL thread). */
        fun onCameraTextureReady(texture: SurfaceTexture)

        /** GL initialisation failed; the app stays up but preview is dead. */
        fun onGlInitFailed(message: String)
    }

    var listener: Listener? = null

    private val glThread = HandlerThread("GlRenderThread").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglCore: EglCore? = null
    private var displaySurface: EGLSurface? = null
    private var quad: GlQuad? = null
    private var pass1Program = 0
    private var pass2Program = 0
    private var oesTexture = 0
    private var surfaceTexture: SurfaceTexture? = null

    private val fboA = OffscreenScreen()       // intermediate levelled frame
    private val fboCapture = OffscreenScreen() // photo output at capture size

    private val stMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    // Camera stream size expressed in upright (portrait) orientation.
    @Volatile
    private var uprightWidth = 1080

    @Volatile
    private var uprightHeight = 1920

    // Front camera preview is mirrored horizontally (video stays un-mirrored).
    @Volatile
    private var mirror = false

    // Colour controls (UI thread writes, GL thread reads).
    @Volatile
    private var isoGain = 1.0f

    @Volatile
    private var exposureEv = 0.0f

    @Volatile
    private var lutIntensity = 0.9f

    private val gamma = 1.0f
    private val contrast = 1.0f
    private val saturation = 1.0f

    // LUT state (only mutated on the GL thread).
    private var lutTextureId = 0
    private var lutSize = 33f
    private var lutTileSize = 35f
    private var lutTilesX = 6f
    private var lutTilesY = 6f
    private var lutEnabled = false
    private val lutTextureCache = HashMap<String, Int>()

    // Video encoder surface.
    private var encoderSurface: EGLSurface? = null
    @Volatile
    private var feedingEncoder = false

    // ---------------------------------------------------------------- start

    fun start() {
        glHandler.post { initDisplaySurface(0) }
    }

    /** The display surface was (re)created: attach or re-attach rendering. */
    fun onSurfaceCreated() {
        glHandler.post {
            if (eglCore == null) initDisplaySurface(0) else recreateDisplaySurface(0)
        }
    }

    /**
     * The display surface was destroyed (screen off / surface recreated by the
     * system). Drop only the window surface; the GL context, programs and the
     * camera SurfaceTexture survive so rendering resumes on the next surface.
     */
    fun onSurfaceDestroyed() {
        glHandler.post {
            displaySurface?.let { eglCore?.releaseSurface(it) }
            displaySurface = null
        }
    }

    private fun retryOrFail(attempt: Int, message: String, retry: () -> Unit) {
        if (attempt + 1 < SURFACE_ATTEMPTS) {
            // The framework can hand us a briefly-invalid surface during app
            // start ("Make sure the SurfaceView ... has a valid Surface").
            // Wait and retry instead of failing the whole session.
            glHandler.postDelayed(retry, 150)
        } else {
            listener?.onGlInitFailed(message)
        }
    }

    private fun initDisplaySurface(attempt: Int) {
        if (eglCore != null) return
        val surface = surfaceHolder.surface
        if (surface == null || !surface.isValid) {
            retryOrFail(attempt, "Surface preview belum siap") { initDisplaySurface(attempt + 1) }
            return
        }
        try {
            eglCore = EglCore()
            displaySurface = eglCore!!.createWindowSurface(surface)
            eglCore!!.makeCurrent(displaySurface!!)

            val vs = readRaw("vertex")
            pass1Program = GlUtil.createProgram(vs, readRaw("passthrough_fragment"))
            pass2Program = GlUtil.createProgram(vs, readRaw("lut_fragment"))
            quad = GlQuad()

            oesTexture = GlUtil.createOesTexture()
            surfaceTexture = SurfaceTexture(oesTexture).apply {
                setOnFrameAvailableListener(this@GlRenderer, glHandler)
            }

            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glDisable(GLES20.GL_CULL_FACE)
            GLES20.glClearColor(0f, 0f, 0f, 1f)

            listener?.onCameraTextureReady(surfaceTexture!!)
        } catch (e: Exception) {
            // Never let the GL thread die the whole process; release what was
            // built so the next attempt starts clean.
            android.util.Log.e(TAG, "GL init failed", e)
            cleanupGl()
            retryOrFail(attempt, e.message ?: e.javaClass.simpleName) {
                initDisplaySurface(attempt + 1)
            }
        }
    }

    private fun recreateDisplaySurface(attempt: Int) {
        val core = eglCore ?: return
        if (displaySurface != null) return
        val surface = surfaceHolder.surface
        if (surface == null || !surface.isValid) {
            if (attempt + 1 < SURFACE_ATTEMPTS) {
                glHandler.postDelayed({ recreateDisplaySurface(attempt + 1) }, 150)
            }
            return
        }
        try {
            displaySurface = core.createWindowSurface(surface)
            core.makeCurrent(displaySurface!!)
        } catch (e: Exception) {
            android.util.Log.e(TAG, "display surface re-attach failed", e)
            displaySurface?.let { core.releaseSurface(it) }
            displaySurface = null
            if (attempt + 1 < SURFACE_ATTEMPTS) {
                glHandler.postDelayed({ recreateDisplaySurface(attempt + 1) }, 150)
            }
        }
    }

    private fun cleanupGl() {
        try {
            surfaceTexture?.release()
        } catch (_: Exception) {
        }
        surfaceTexture = null
        GlUtil.deleteTexture(oesTexture)
        oesTexture = 0
        displaySurface?.let { eglCore?.releaseSurface(it) }
        displaySurface = null
        eglCore?.release()
        eglCore = null
    }

    private fun readRaw(name: String): String = when (name) {
        "vertex" -> context.resources.openRawResource(R.raw.vertex).bufferedReader().use { it.readText() }
        "passthrough_fragment" -> context.resources.openRawResource(R.raw.passthrough_fragment)
            .bufferedReader().use { it.readText() }
        "lut_fragment" -> context.resources.openRawResource(R.raw.lut_fragment)
            .bufferedReader().use { it.readText() }
        else -> throw IllegalArgumentException("Unknown shader $name")
    }

    // ------------------------------------------------------ camera plumbing

    fun cameraSurfaceTexture(): SurfaceTexture? = surfaceTexture

    /** Current Steady crop factor (for tap-to-focus coordinate mapping). */
    fun cropScale(): Float = stabilizer.sample()[3]

    /** [width, height] of the upright stream rendered into FBO A. */
    fun uprightSize(): IntArray = intArrayOf(uprightWidth, uprightHeight)

    /** True while pass 1 mirrors the preview (front camera). */
    fun isMirroring(): Boolean = mirror

    /**
     * Called by CameraEngine when the stream size is known (portrait-swaps for
     * 90/270 mounts). Runs entirely on the GL thread and invokes [onDone]
     * afterwards so camera code can sequence session creation safely.
     */
    fun setStreamSize(
        sensorOrientation: Int,
        sensorWidth: Int,
        sensorHeight: Int,
        onDone: () -> Unit = {}
    ) {
        glHandler.post {
            if (sensorOrientation == 90 || sensorOrientation == 270) {
                uprightWidth = sensorHeight
                uprightHeight = sensorWidth
            } else {
                uprightWidth = sensorWidth
                uprightHeight = sensorHeight
            }
            surfaceTexture?.setDefaultBufferSize(sensorWidth, sensorHeight)
            onDone()
        }
    }

    /** Mirrors pass 1 horizontally (front camera). */
    fun setMirror(enabled: Boolean) {
        glHandler.post { mirror = enabled }
    }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture) {
        glHandler.post { renderFrame() }
    }

    // --------------------------------------------------------------- render

    /** A failure in any GL pass must never kill the process; skip the frame. */
    private fun renderFrame() {
        try {
            renderFrameInner()
        } catch (e: Exception) {
            android.util.Log.e(TAG, "render frame failed", e)
        }
    }

    private fun renderFrameInner() {
        val st = surfaceTexture ?: return
        val core = eglCore ?: return
        val disp = displaySurface ?: return
        val q = quad ?: return

        // -------- pass 1: OES -> levelled FBO --------
        st.updateTexImage()
        st.getTransformMatrix(stMatrix)
        val stab = stabilizer.sample()

        // Some OEM HALs (e.g. vivo/OriginOS front camera) already mirror the
        // feed inside the SurfaceTexture transform matrix. Detect it via the
        // determinant sign so we do not apply a second, cancelling flip.
        val stDet = stMatrix[0] * stMatrix[5] - stMatrix[1] * stMatrix[4]
        val deviceMirrors = stDet < 0f
        val previewFlip = if (mirror && !deviceMirrors) -1f else 1f

        val fboW = uprightWidth
        val fboH = uprightHeight
        fboA.bind(fboW, fboH)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // MVP = translate(-pan) * scale(crop) * rotate(roll).
        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.translateM(mvpMatrix, 0, -stab[1], -stab[2], 0f)
        Matrix.scaleM(mvpMatrix, 0, previewFlip * stab[3], stab[3], 1f)
        Matrix.rotateM(mvpMatrix, 0, stab[0], 0f, 0f, 1f)
        q.draw(pass1Program, mvpMatrix, stMatrix)
        fboA.unbind()

        // -------- pass 2a: FBO -> screen (aspect-cover, no letterbox) --------
        core.makeCurrent(disp)
        val viewW = core.surfaceWidth(disp)
        val viewH = core.surfaceHeight(disp)
        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // Non-uniform "cover": image drawn at (sx*viewW) x (sy*viewH) pixels,
        // aspect preserved, overflow cropped. Pick the smaller scale of each
        // axis (>= 1) so the frame always fills the whole view.
        val sx = maxOf(
            1f,
            (fboW.toFloat() / fboH) * (viewH.toFloat() / viewW)
        )
        val sy = maxOf(
            1f,
            (viewW.toFloat() / viewH) * (fboH.toFloat() / fboW)
        )
        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.scaleM(mvpMatrix, 0, sx, sy, 1f)
        GLES20.glUseProgram(pass2Program)
        applyPass2Uniforms(fboA.textureId)
        q.draw(pass2Program, mvpMatrix, GlQuad.IDENTITY)
        core.swapBuffers(disp)

        // -------- pass 2b: FBO -> encoder (while recording) --------
        if (feedingEncoder) {
            val enc = encoderSurface ?: return
            core.makeCurrent(enc)
            val encW = core.surfaceWidth(enc)
            val encH = core.surfaceHeight(enc)
            GLES20.glViewport(0, 0, encW, encH)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            // Same cover math as the screen pass; the encoder surface shares
            // the FBO aspect in practice, so this normally resolves to 1:1.
            val esx = maxOf(
                1f,
                (fboW.toFloat() / fboH) * (encH.toFloat() / encW)
            )
            val esy = maxOf(
                1f,
                (encW.toFloat() / encH) * (fboH.toFloat() / fboW)
            )
            Matrix.setIdentityM(mvpMatrix, 0)
            // Saved videos must be un-mirrored: undo whatever the preview shows
            // (device HAL mirror and/or our preview flip cancel each other).
            val emx = if (mirror) -previewFlip else 1f
            Matrix.scaleM(mvpMatrix, 0, emx * esx, esy, 1f)
            GLES20.glUseProgram(pass2Program)
            applyPass2Uniforms(fboA.textureId)
            q.draw(pass2Program, mvpMatrix, GlQuad.IDENTITY)
            // Deterministic, zero-based PTS: frame N lands at exactly
            // N / fps seconds. Zero-based matters: the audio track is also
            // zero-based, and MediaMuxer derives MP4 duration from the
            // absolute PTS span - a huge uptime base inflated short clips
            // into multi-hour durations.
            core.setPresentationTime(enc, videoFramesFed * 1_000_000_000L / fpsTarget)
            videoFramesFed++
            core.swapBuffers(enc)
            core.makeCurrent(disp)
        }
    }

    /** Binds textures + shader uniforms for the LUT/colour pass (program already current). */
    private fun applyPass2Uniforms(srcTexture: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pass2Program, "sTexture"), 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        if (lutEnabled) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTextureId)
        } else {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pass2Program, "sLut"), 1)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uLutEnabled"), if (lutEnabled) 1f else 0f)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uLutIntensity"), lutIntensity)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uIso"), isoGain)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uGamma"), gamma)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uContrast"), contrast)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uSaturation"), saturation)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uExposureComp"), exposureEv)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uLutSize"), lutSize)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uLutTileSize"), lutTileSize)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uLutTilesX"), lutTilesX)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uLutTilesY"), lutTilesY)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    // --------------------------------------------------------------- colour

    fun setIsoGain(gain: Float) {
        isoGain = gain.coerceIn(1f, 8f)
    }

    fun setExposureCompensation(ev: Float) {
        exposureEv = ev.coerceIn(-2f, 2f)
    }

    /** Global LUT blend strength (0.1..1.0), adjustable from Settings. */
    fun setLutIntensity(strength: Float) {
        lutIntensity = strength.coerceIn(0.1f, 1f)
    }

    /** Uploads (or reuses) the packed LUT texture and activates the look. */
    fun setLut(packed: LutProcessor.PackedLut) {
        glHandler.post {
            val cached = lutTextureCache[packed.look.id]
            val id = if (cached != null) {
                cached
            } else {
                val tex = GlUtil.createTextureId()
                GlUtil.uploadRgbaTexture(tex, packed.width, packed.height, packed.rgba)
                lutTextureCache[packed.look.id] = tex
                tex
            }
            lutTextureId = id
            lutSize = packed.gridSize.toFloat()
            lutTileSize = packed.tileSize.toFloat()
            val tiles = kotlin.math.ceil(kotlin.math.sqrt(packed.gridSize.toDouble())).toInt()
            lutTilesX = tiles.toFloat()
            lutTilesY = tiles.toFloat()
            lutEnabled = true
        }
    }

    fun clearLut() {
        glHandler.post { lutEnabled = false }
    }

    // --------------------------------------------------------------- video

    /** Starts feeding frames into [surface] (a MediaCodec input surface). */
    /**
     * Starts feeding frames into [surface] (a MediaCodec input surface).
     * [onReady] reports false if the EGL encoder surface could not be created,
     * so the caller can abort the recording cleanly instead of hanging.
     */
    fun attachEncoder(surface: Surface, fps: Int, onReady: (Boolean) -> Unit = {}) {
        glHandler.post {
            val core = eglCore
            // Fresh zero-based timeline for every recording.
            videoFramesFed = 0L
            fpsTarget = fps.coerceAtLeast(1)
            encoderSurface = try {
                core?.createWindowSurface(surface)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "encoder EGL surface failed", e)
                null
            }
            feedingEncoder = core != null && encoderSurface != null
            onReady(feedingEncoder)
        }
    }

    /** Stops feeding; safe to release the encoder surface afterwards. */
    fun detachEncoder(onDetached: () -> Unit = {}) {
        glHandler.post {
            feedingEncoder = false
            encoderSurface?.let { eglCore?.releaseSurface(it) }
            encoderSurface = null
            onDetached()
        }
    }

    // --------------------------------------------------------------- photos

    /**
     * Renders an already-converted RGBA frame through the LUT pipeline at full
     * resolution and hands a bottom-up RGBA buffer to [onDone] on the GL thread.
     */
    /**
     * Renders an already-converted RGBA frame through the LUT pipeline at full
     * resolution and hands an upright RGBA buffer to [onDone] on the GL thread.
     * On any failure [onDone] is invoked with null so the caller can reset its
     * capture state instead of hanging.
     */
    fun renderPhoto(rgba: ByteBuffer, width: Int, height: Int, onDone: (ByteBuffer?) -> Unit) {
        glHandler.post {
            var srcTex = 0
            try {
                val q = quad ?: return@post onDone(null)
                if (eglCore == null) return@post onDone(null)

                srcTex = GlUtil.createTextureId()
                GlUtil.uploadRgbaTexture(srcTex, width, height, rgba)

                val stab = stabilizer.sample()
                fboCapture.bind(width, height)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                Matrix.setIdentityM(mvpMatrix, 0)
                Matrix.translateM(mvpMatrix, 0, -stab[1], -stab[2], 0f)
                val pmx = if (mirror) -1f else 1f
                Matrix.scaleM(mvpMatrix, 0, pmx * stab[3], stab[3], 1f)
                Matrix.rotateM(mvpMatrix, 0, stab[0], 0f, 0f, 1f)

                GLES20.glUseProgram(pass2Program)
                applyPass2Uniforms(srcTex)
                q.draw(pass2Program, mvpMatrix, GlQuad.IDENTITY)

                val out = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
                fboCapture.readPixels(out)
                flipRows(out, width, height)
                onDone(out)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "photo render failed", e)
                onDone(null)
            } finally {
                if (srcTex != 0) GlUtil.deleteTexture(srcTex)
                fboCapture.unbind()
            }
        }
    }

    /** In-place vertical flip of a direct RGBA buffer (GL is bottom-up). */
    private fun flipRows(buf: ByteBuffer, width: Int, height: Int) {
        val rowBytes = width * 4
        val topRow = ByteArray(rowBytes)
        val bottomRow = ByteArray(rowBytes)
        var top = 0
        var bottom = (height - 1) * rowBytes
        while (top < bottom) {
            buf.position(top)
            buf.get(topRow)
            buf.position(bottom)
            buf.get(bottomRow)
            buf.position(top)
            buf.put(bottomRow)
            buf.position(bottom)
            buf.put(topRow)
            top += rowBytes
            bottom -= rowBytes
        }
        buf.position(0)
    }

    fun release() {
        glHandler.post {
            feedingEncoder = false
            encoderSurface?.let { eglCore?.releaseSurface(it) }
            encoderSurface = null
            fboA.release()
            fboCapture.release()
            surfaceTexture?.release()
            surfaceTexture = null
            GlUtil.deleteTexture(oesTexture)
            lutTextureCache.values.forEach { GlUtil.deleteTexture(it) }
            lutTextureCache.clear()
            eglCore?.release()
            eglCore = null
            glThread.quitSafely()
        }
    }

    // Recording timeline (GL thread only).
    private var videoFramesFed = 0L
    private var fpsTarget = 30

    companion object {
        private const val TAG = "GlRenderer"
        private const val SURFACE_ATTEMPTS = 40 // ~6 s of retries at 150 ms
    }
}
