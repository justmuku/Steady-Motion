package com.steadymotion.camera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Range
import android.util.Size
import android.view.Surface
import com.steadymotion.camera.gl.GlRenderer
import com.steadymotion.camera.media.ImageSaver
import com.steadymotion.camera.media.YuvToRgbConverter
import com.steadymotion.camera.rec.VideoRecorder
import java.util.concurrent.Executors

/**
 * Camera2 controller. One preview SurfaceTexture stream (shared by preview,
 * and by the video encoder through the GL pipeline), one full-res YUV stream
 * for photos, and a MediaCodec input surface wired in while recording.
 * All camera operations run on a dedicated handler thread; callbacks are
 * delivered on the main thread.
 */
class CameraEngine(
    private val context: Context,
    private val renderer: GlRenderer
) {

    enum class Mode { PHOTO, VIDEO }
    enum class FlashMode { OFF, AUTO, ON }
    enum class Lens { BACK, FRONT }

    /** Portrait encoder dimensions; camera stream picks the matching 16:9 size. */
    enum class Quality(
        val encW: Int,
        val encH: Int,
        val fps: Int,
        val bitrate: Int,
        val label: String
    ) {
        HD_30(1080, 1920, 30, 14_000_000, "1080p · 30fps"),
        HD_60(1080, 1920, 60, 20_000_000, "1080p · 60fps"),
        UHD_30(2160, 3840, 30, 45_000_000, "4K · 30fps")
    }

    interface Listener {
        fun onCameraOpened(lens: Lens)
        fun onCameraError(message: String)
        fun onPhotoCaptureStarted()
        fun onPhotoSaved(uri: Uri?)
        fun onRecordStarted()
        fun onRecordFinished(success: Boolean)
    }

    var listener: Listener? = null

    // Current settings (main thread writes).
    var mode = Mode.PHOTO
        private set
    var quality = Quality.HD_30
        private set
    var flash = FlashMode.OFF
        private set
    var steadyEnabled = true
        private set
    var micEnabled = true
        private set

    /** JPEG encode quality for stills (Settings, 80..100). */
    @Volatile
    var jpegQuality = 95
    var lens = Lens.BACK
        private set
    var zoomRatio = 1f
        private set

    // Threads.
    private val cameraThread = HandlerThread("CameraThread").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val photoExecutor = Executors.newSingleThreadExecutor()
    private val photoThread = HandlerThread("PhotoThread").apply { start() }
    private val photoHandler = Handler(photoThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())

    // Camera objects (camera thread only).
    private var cameraId: String? = null
    private var characteristics: CameraCharacteristics? = null
    private var sensorOrientation = 90
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var recorder: VideoRecorder? = null
    private var configureRetries = 0

    // Tap-to-focus metering region (active-array coordinates), null = center.
    private var afRect: android.hardware.camera2.params.MeteringRectangle? = null

    // Sizes.
    private lateinit var previewSizes: Array<Size>       // SurfaceTexture-capable
    private lateinit var photoSizes: Array<Size>         // YUV_420_888 4:3
    private var photoSize = Size(4000, 3000)
    private var fpsRanges: Array<Range<Int>> = arrayOf()

    // Photo buffer reused between captures.
    private var photoRgba: java.nio.ByteBuffer? = null
    @Volatile
    private var photoInFlight = false

    @Volatile
    private var recording = false

    // ------------------------------------------------------------------ open

    @SuppressLint("MissingPermission")
    fun open(lens: Lens) {
        cameraHandler.post {
            this.lens = lens
            afRect = null // new lens: drop the old tap-focus point
            try {
                closeQuiet()
                val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val id = pickCamera(manager, lens)
                if (id == null) {
                    notifyError("Kamera tidak ditemukan")
                    return@post
                }
                cameraId = id
                val chars = manager.getCameraCharacteristics(id)
                characteristics = chars
                sensorOrientation =
                    chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

                previewSizes = chars.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
                )!!.getOutputSizes(android.graphics.SurfaceTexture::class.java) ?: arrayOf()
                val yuvSizes = chars.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
                )!!.getOutputSizes(android.graphics.ImageFormat.YUV_420_888) ?: arrayOf()

                photoSizes = yuvSizes.filter { isAspect(it, 4f / 3f) }.toTypedArray()
                photoSize = (photoSizes.maxByOrNull { it.width.toLong() * it.height }
                    ?: yuvSizes.maxByOrNull { it.width.toLong() * it.height }
                    ?: Size(4000, 3000))
                fpsRanges = chars.get(
                    CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
                ) ?: arrayOf()

                val reader = ImageReader.newInstance(
                    photoSize.width, photoSize.height,
                    android.graphics.ImageFormat.YUV_420_888, 2
                )
                reader.setOnImageAvailableListener(onImageAvailable, photoHandler)
                imageReader = reader
                photoRgba = YuvToRgbConverter.allocateRgba(photoSize.width, photoSize.height)

                manager.openCamera(id, deviceCallback, cameraHandler)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "open failed", e)
                notifyError("Gagal membuka kamera: ${e.message}")
            }
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            device = camera
            configureMode()
            mainHandler.post { listener?.onCameraOpened(lens) }
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (device === camera) device = null
            notifyError("Kamera terputus")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (device === camera) device = null
            notifyError("Kamera error ($error)")
        }
    }

    // ----------------------------------------------------------------- modes

    /** Rebuilds the session for the current mode (photo stream vs video stream). */
    fun setMode(mode: Mode) {
        cameraHandler.post {
            if (recording || device == null) return@post
            this.mode = mode
            configureMode()
        }
    }

    fun setQuality(quality: Quality) {
        cameraHandler.post {
            if (recording || device == null) return@post
            this.quality = quality
            if (mode == Mode.VIDEO) configureMode()
        }
    }

    fun setFlash(mode: FlashMode) {
        cameraHandler.post {
            this.flash = mode
            applyRepeating()
        }
    }

    fun setSteady(enabled: Boolean) {
        cameraHandler.post {
            this.steadyEnabled = enabled
            applyRepeating()
        }
    }

    fun setMic(enabled: Boolean) {
        micEnabled = enabled
    }

    fun setJpegQuality(quality: Int) {
        jpegQuality = quality.coerceIn(80, 100)
    }

    /**
     * Tap-to-focus: [nx, ny] are the tapped point in preview-view coordinates
     * (0..1); [cropScale] is the current Steady crop applied by the renderer.
     * Converts the point into active-array metering coordinates accounting
     * for the stabilisation crop, front-camera mirroring and the sensor mount
     * rotation, updates AF/AE regions and fires an AF trigger.
     */
    fun focusAt(nx: Float, ny: Float, cropScale: Float) {
        cameraHandler.post {
            val chars = characteristics ?: return@post
            val array = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post

            // 1) Undo the cover-fit + Steady crop: view point -> upright frame point.
            val (uprightWidth, uprightHeight) = renderer.uprightSize().let { it[0] to it[1] }
            val mirror = renderer.isMirroring()
            val ux = ((nx - 0.5f) * uprightWidth / cropScale + uprightWidth / 2f)
                .coerceIn(0f, uprightWidth.toFloat())
            val uy = ((ny - 0.5f) * uprightHeight / cropScale + uprightHeight / 2f)
                .coerceIn(0f, uprightHeight.toFloat())

            // 2) Undo the preview mirror: the displayed x is flipped when we
            // mirror the front camera ourselves.
            val fx = if (mirror && lens == Lens.FRONT) uprightWidth - ux else ux
            val fy = uy

            // 3) Rotate upright coordinates into sensor coordinates.
            val unx = fx / uprightWidth
            val uny = fy / uprightHeight
            val sx: Float
            val sy: Float
            when (sensorOrientation) {
                90 -> { sx = uny; sy = 1f - unx }
                270 -> { sx = 1f - uny; sy = unx }
                180 -> { sx = 1f - unx; sy = 1f - uny }
                else -> { sx = unx; sy = uny }
            }

            // 4) Active-array metering rectangle (~10% of the array), clamped.
            val cw = array.width()
            val ch = array.height()
            val half = (minOf(cw, ch) * 0.05f).toInt().coerceAtLeast(16)
            val cx = (sx * cw).toInt().coerceIn(half, cw - half - 1)
            val cy = (sy * ch).toInt().coerceIn(half, ch - half - 1)
            val rect = android.hardware.camera2.params.MeteringRectangle(
                cx - half, cy - half, half * 2, half * 2,
                android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MAX - 1
            )
            afRect = rect
            applyRepeating()

            // 5) Fire a one-shot AF trigger so the HAL re-focuses immediately.
            try {
                val camera = device ?: return@post
                val trigger = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                trigger.addTarget(previewSurfaceOrThrow())
                trigger.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
                trigger.set(
                    CaptureRequest.CONTROL_AF_TRIGGER,
                    CameraMetadata.CONTROL_AF_TRIGGER_START
                )
                trigger.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                trigger.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                session?.capture(trigger.build(), null, cameraHandler)
                // Trigger is consumed by the single capture; the repeating
                // request (IDLE) then completes the focus cycle.
            } catch (e: Exception) {
                android.util.Log.w(TAG, "AF trigger failed", e)
            }
        }
    }

    fun setZoomRatio(ratio: Float) {
        cameraHandler.post {
            val chars = characteristics ?: return@post
            val max = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            zoomRatio = ratio.coerceIn(1f, max)
            applyRepeating()
        }
    }

    // ------------------------------------------------------------- session

    private fun configureMode() {
        val camera = device ?: return
        // The GL thread creates the camera SurfaceTexture asynchronously; wait
        // for it (bounded) so the first session always has a valid surface.
        if (renderer.cameraSurfaceTexture() == null) {
            if (++configureRetries > 100) { // ~5 s at 50 ms
                configureRetries = 0
                notifyError("Kamera tidak siap (GL belum aktif)")
                return
            }
            cameraHandler.postDelayed({ configureMode() }, 50)
            return
        }
        configureRetries = 0
        val size = if (mode == Mode.PHOTO) {
            pickPhotoPreviewSize()
        } else {
            pickVideoStreamSize()
        }
        renderer.setStreamSize(sensorOrientation, size.width, size.height) {
            cameraHandler.post {
                val outputs = ArrayList<Surface>().apply {
                    add(previewSurfaceOrThrow())
                    imageReader?.let { add(it.surface) }
                }
                createSession(outputs)
            }
        }
    }

    private fun createSession(
        outputs: List<Surface>,
        onConfigured: (() -> Unit)? = null,
        onConfigFailed: (() -> Unit)? = null
    ) {
        val camera = device ?: return
        session?.close()
        session = null
        try {
            camera.createCaptureSession(
                outputs,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (device !== camera) return
                        session = s
                        applyRepeating()
                        // Callers that must not proceed before the session is
                        // live (e.g. video recording) hook in here.
                        onConfigured?.invoke()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        notifyError("Gagal menyiapkan kamera")
                        onConfigFailed?.invoke()
                    }
                },
                cameraHandler
            )
        } catch (e: Exception) {
            android.util.Log.e(TAG, "createCaptureSession failed", e)
            notifyError("Gagal menyiapkan kamera")
            onConfigFailed?.invoke()
        }
    }

    private fun applyRepeating() {
        val camera = device ?: return
        val s = session ?: return
        try {
            val template = if (mode == Mode.VIDEO || recording) {
                CameraDevice.TEMPLATE_RECORD
            } else {
                CameraDevice.TEMPLATE_PREVIEW
            }
            val builder = camera.createCaptureRequest(template)
            builder.addTarget(previewSurfaceOrThrow())
            // The encoder surface is intentionally NOT a camera target: GL is
            // the single producer (Grafika pattern). Two producers on one
            // BufferQueue (camera HAL + EGL) conflict and starve the encoder.

            // Focus / exposure.
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
            builder.set(
                CaptureRequest.CONTROL_AE_MODE,
                CameraMetadata.CONTROL_AE_MODE_ON
            )

            // Tap-to-focus metering regions (active-array coordinates).
            afRect?.let { rect ->
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
            }

            // FPS.
            val fps = if (recording) quality.fps else 30
            selectFpsRange(fps)?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }

            // Hardware stabilisation rides alongside the digital Steady crop.
            if (steadyEnabled && recording) {
                val modes = characteristics?.get(
                    CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES
                )
                if (modes?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    )
                }
                val oisModes = characteristics?.get(
                    CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
                )
                if (oisModes?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
                    builder.set(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                }
            }

            // Flash torch during preview/recording when hard-on.
            if (flash == FlashMode.ON) {
                builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
            }

            applyZoom(builder)
            s.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: Exception) {
            android.util.Log.e(TAG, "applyRepeating failed", e)
        }
    }

    private fun applyZoom(builder: CaptureRequest.Builder) {
        if (zoomRatio <= 1f) return
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
        } else {
            val chars = characteristics ?: return
            val array = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val max = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            val cropW = (array.width() / zoomRatio).toInt()
            val cropH = (array.height() / zoomRatio).toInt()
            val left = array.left + (array.width() - cropW) / 2
            val top = array.top + (array.height() - cropH) / 2
            builder.set(
                CaptureRequest.SCALER_CROP_REGION,
                android.graphics.Rect(left, top, left + cropW, top + cropH)
            )
            @Suppress("UNUSED_EXPRESSION") max
        }
    }

    // ---------------------------------------------------------------- photos

    fun takePhoto() {
        cameraHandler.post {
            val camera = device ?: return@post
            val reader = imageReader ?: return@post
            if (recording || photoInFlight || mode != Mode.PHOTO) return@post
            if (reader.maxImages == 0) return@post
            photoInFlight = true
            mainHandler.post { listener?.onPhotoCaptureStarted() }
            try {
                val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                builder.addTarget(reader.surface)
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
                when (flash) {
                    FlashMode.OFF -> builder.set(
                        CaptureRequest.CONTROL_AE_MODE,
                        CameraMetadata.CONTROL_AE_MODE_ON
                    )
                    FlashMode.AUTO -> builder.set(
                        CaptureRequest.CONTROL_AE_MODE,
                        CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                    )
                    FlashMode.ON -> builder.set(
                        CaptureRequest.CONTROL_AE_MODE,
                        CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                    )
                }
                builder.set(
                    CaptureRequest.EDGE_MODE,
                    CameraMetadata.EDGE_MODE_FAST
                )
                builder.set(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CameraMetadata.NOISE_REDUCTION_MODE_FAST
                )
                // WYSIWYG: pin every still-capture ISP block to the FAST
                // profile the preview uses. TEMPLATE_STILL_CAPTURE defaults
                // to HIGH_QUALITY variants on several HALs, which route the
                // YUV still through a darker tone/shading pipeline than the
                // live view (photo looked 2+ stops darker with a blue cast).
                builder.set(
                    CaptureRequest.CONTROL_CAPTURE_INTENT,
                    CameraMetadata.CONTROL_CAPTURE_INTENT_PREVIEW
                )
                builder.set(
                    CaptureRequest.TONEMAP_MODE,
                    CameraMetadata.TONEMAP_MODE_FAST
                )
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_MODE,
                    CameraMetadata.COLOR_CORRECTION_MODE_FAST
                )
                builder.set(
                    CaptureRequest.SHADING_MODE,
                    CameraMetadata.SHADING_MODE_FAST
                )
                builder.set(
                    CaptureRequest.HOT_PIXEL_MODE,
                    CameraMetadata.HOT_PIXEL_MODE_FAST
                )
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                    CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_FAST
                )
                builder.set(
                    CaptureRequest.CONTROL_AWB_MODE,
                    CameraMetadata.CONTROL_AWB_MODE_AUTO
                )
                applyZoom(builder)
                session?.capture(builder.build(), null, cameraHandler)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "takePhoto failed", e)
                photoInFlight = false
                mainHandler.post { listener?.onPhotoSaved(null) }
            }
        }
    }

    private val onImageAvailable = ImageReader.OnImageAvailableListener { reader ->
        val image = try {
            reader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return@OnImageAvailableListener
        val w = image.width
        val h = image.height
        val rgba = photoRgba ?: run {
            image.close()
            return@OnImageAvailableListener
        }

        photoExecutor.execute {
            try {
                YuvToRgbConverter.convert(image, rgba)
            } finally {
                image.close()
            }
            renderer.renderPhoto(rgba, w, h) { out ->
                if (out == null) {
                    // GL pipeline failed; reset capture state, notify failure.
                    photoInFlight = false
                    mainHandler.post { listener?.onPhotoSaved(null) }
                    return@renderPhoto
                }
                // GL thread; hand the finished pixels to the save executor.
                photoExecutor.execute {
                    val exif = when (sensorOrientation) {
                        90 -> 6
                        270 -> 8
                        else -> 1
                    }
                    val uriStr = ImageSaver.savePhoto(
                        context.applicationContext, out, w, h, exif, jpegQuality
                    )
                    val uri = uriStr?.let { Uri.parse(it) }
                    photoInFlight = false
                    mainHandler.post { listener?.onPhotoSaved(uri) }
                }
            }
        }
    }

    // ---------------------------------------------------------------- record

    fun startRecording() {
        cameraHandler.post {
            val camera = device ?: return@post
            if (recording || photoInFlight) return@post

            val stream = pickVideoStreamSize()
            val encW = quality.encW
            val encH = quality.encH
            val path = ImageSaver.newVideoPath(context)
            val rec = VideoRecorder(
                encW, encH, quality.fps, quality.bitrate, micEnabled, path
            )
            val inputSurface = try {
                rec.prepare()
            } catch (e: Exception) {
                android.util.Log.e(TAG, "encoder prepare failed", e)
                notifyError("Encoder video gagal disiapkan")
                return@post
            }
            recorder = rec
            recordingSurfaceRef = inputSurface
            recording = true

            // Single-output session stays untouched (camera keeps feeding the
            // shared SurfaceTexture); GL broadcast is what feeds the encoder.
            // Only the SurfaceTexture buffer size moves to the video size.
            renderer.setStreamSize(sensorOrientation, stream.width, stream.height) {
                cameraHandler.post {
                    // Re-sync the repeating request (video template: fps,
                    // hardware stabilisation) without rebuilding the session.
                    applyRepeating()
                    renderer.attachEncoder(inputSurface, quality.fps) { ok ->
                        cameraHandler.post {
                            if (!ok) {
                                // Encoder surface unusable: abort cleanly
                                // instead of hanging with a dead recording.
                                recording = false
                                recorder = null
                                recordingSurfaceRef = null
                                Thread { rec.cancel() }.start()
                                notifyError("Perekaman tidak dapat dimulai")
                                mainHandler.post { listener?.onRecordFinished(false) }
                                configureMode()
                                return@post
                            }
                            rec.start(object : VideoRecorder.Listener {
                                override fun onRecordStarted() {
                                    mainHandler.post { listener?.onRecordStarted() }
                                }

                                override fun onRecordFinished(success: Boolean) {
                                    val published = ImageSaver.publishVideo(
                                        context.applicationContext, path
                                    )
                                    val uri = if (success) Uri.parse(published ?: path) else null
                                    mainHandler.post {
                                        listener?.onRecordFinished(success && uri != null)
                                    }
                                    // Restore the photo-mode session.
                                    cameraHandler.post {
                                        recording = false
                                        recorder = null
                                        recordingSurfaceRef = null
                                        configureMode()
                                    }
                                }
                            })
                        }
                    }
                }
            }
        }
    }

    fun stopRecording() {
        cameraHandler.post {
            if (!recording) return@post
            val rec = recorder ?: return@post
            recording = false
            renderer.detachEncoder {
                // GL thread; final frame already swapped. Finalise on a worker.
                Thread {
                    rec.stop() // joins the drain thread
                }.start()
            }
        }
    }

    private fun recorderInputSurface(): Surface? = recordingSurfaceRef

    private var recordingSurfaceRef: Surface? = null

    // --------------------------------------------------------------- switch

    fun switchLens(lens: Lens) {
        open(lens)
    }

    // ---------------------------------------------------------------- close

    fun close() {
        cameraHandler.post {
            closeQuiet()
        }
    }

    private fun closeQuiet() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            device?.close()
        } catch (_: Exception) {
        }
        device = null
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        recorderInputSurfaceCleanup()
    }

    private fun recorderInputSurfaceCleanup() {
        recordingSurfaceRef = null
        recorder?.let { rec ->
            // Finalise any in-flight recording without blocking the camera thread.
            Thread { rec.stop() }.start()
        }
        recorder = null
    }

    // ----------------------------------------------------------------- sizes

    private fun previewSurfaceOrThrow(): Surface {
        if (previewSurface == null) {
            val st = renderer.cameraSurfaceTexture()
                ?: throw IllegalStateException("GL texture not ready")
            previewSurface = Surface(st)
        }
        return previewSurface!!
    }

    private fun isAspect(size: Size, aspect: Float, tol: Float = 0.05f): Boolean {
        val a = size.width.toFloat() / size.height
        return Math.abs(a - aspect) / aspect < tol
    }

    /** Largest 4:3 stream that keeps preview rendering cheap (~1080p class). */
    private fun pickPhotoPreviewSize(): Size {
        // Cap at 1920 wide: pass 1 renders every preview frame, and a 4000px
        // FBO needlessly stresses the GPU while capture still uses full res.
        val candidates = previewSizes.filter { isAspect(it, 4f / 3f) && it.width <= 1920 }
        return candidates.maxByOrNull { it.width.toLong() * it.height } ?: previewSizes.maxByOrNull {
            it.width.toLong() * it.height
        } ?: Size(1920, 1440)
    }

    /** 16:9 stream matching the video quality (falls back gracefully). */
    private fun pickVideoStreamSize(): Size {
        val targetW = quality.encH // landscape long side of the encoder size
        val targetH = quality.encW
        val exact = previewSizes.filter {
            it.width == targetW && it.height == targetH
        }
        if (exact.isNotEmpty()) return exact[0]
        val candidates = previewSizes.filter { isAspect(it, 16f / 9f) && it.width <= targetW }
        return candidates.maxByOrNull { it.width.toLong() * it.height }
            ?: previewSizes.filter { isAspect(it, 16f / 9f) }.maxByOrNull { it.width.toLong() * it.height }
            ?: previewSizes.minByOrNull { it.width.toLong() * it.height }
            ?: Size(1920, 1080)
    }

    private fun selectFpsRange(fps: Int): Range<Int>? {
        if (fpsRanges.isEmpty()) return null
        fpsRanges.firstOrNull { it.upper == fps && it.lower == fps }?.let { return it }
        fpsRanges.firstOrNull { it.upper == fps }?.let { return it }
        return fpsRanges.firstOrNull { it.lower <= fps && fps <= it.upper } ?: fpsRanges[0]
    }

    private fun pickCamera(manager: CameraManager, lens: Lens): String? {
        return manager.cameraIdList.firstOrNull { id ->
            val facing = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING)
            when (lens) {
                Lens.BACK -> facing == CameraCharacteristics.LENS_FACING_BACK
                Lens.FRONT -> facing == CameraCharacteristics.LENS_FACING_FRONT
            }
        } ?: manager.cameraIdList.firstOrNull()
    }

    private fun notifyError(message: String) {
        mainHandler.post { listener?.onCameraError(message) }
    }

    companion object {
        private const val TAG = "CameraEngine"
    }
}
