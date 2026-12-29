package com.steadymotion.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.SeekBar
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.steadymotion.camera.camera.CameraEngine
import com.steadymotion.camera.gl.GlRenderer
import com.steadymotion.camera.gl.LutProcessor
import com.steadymotion.camera.stab.Stabilizer

class MainActivity : AppCompatActivity(), GlRenderer.Listener {

    // Core components.
    private lateinit var stabilizer: Stabilizer
    private lateinit var lutProcessor: LutProcessor
    private var renderer: GlRenderer? = null
    private var engine: CameraEngine? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    // UI.
    private lateinit var previewView: SurfaceView
    private lateinit var gridOverlay: View
    private lateinit var timerCountdown: TextView
    private lateinit var recordTimerText: TextView
    private lateinit var chipQuality: TextView
    private lateinit var chipMic: TextView
    private lateinit var chipTimer: TextView
    private lateinit var chipGrid: TextView
    private lateinit var chipSteady: TextView
    private lateinit var filterStrip: LinearLayout
    private lateinit var btnFlash: ImageView
    private lateinit var flashLabel: TextView
    private lateinit var shutterContainer: FrameLayout
    private lateinit var shutterInner: View
    private lateinit var modePhoto: TextView
    private lateinit var modeVideo: TextView
    private lateinit var focusRing: View
    private lateinit var settingsPanel: View
    private lateinit var chipSettings: TextView
    private lateinit var seekLutIntensity: SeekBar
    private lateinit var labelLutIntensity: TextView
    private lateinit var seekJpegQuality: SeekBar
    private lateinit var labelJpegQuality: TextView
    private lateinit var btnSettingsClose: TextView

    // Persisted settings.
    private val settingsPrefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var lutIntensityPref = 0.9f
    private var jpegQualityPref = 95

    // Settings.
    private var isVideoMode = false
    private var isRecording = false
    private var steadyOn = true
    private var timerIndex = 0 // 0 = off, 1 = 3s, 2 = 10s
    private val timerValues = intArrayOf(0, 3, 10)
    private var gridOn = false
    private var activeLookId = "original"
    private val packedLuts = HashMap<String, LutProcessor.PackedLut>()

    // User-imported LUT registry (persisted in SharedPreferences as JSON).
    private val lutPrefs by lazy {
        getSharedPreferences("lut_registry", MODE_PRIVATE)
    }
    private val lutImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importLutFromUri(uri)
        }

    // One-shot surface callback so GL init waits for a real Surface.
    private val surfaceReadyCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            createAndStartPipeline()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

        override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
    }

    // Guards against double pipeline start (onCreate + onResume + permission
    // callback can all race for it) and against stale surface callbacks.
    private var pipelineStarted = false

    // Recording timer.
    private var recordStartMs = 0L
    private val recordTick = object : Runnable {
        override fun run() {
            val elapsed = (System.currentTimeMillis() - recordStartMs) / 1000
            recordTimerText.text = String.format(
                java.util.Locale.US, "%02d:%02d", elapsed / 60, elapsed % 60
            )
            mainHandler.postDelayed(this, 500)
        }
    }

    // Permissions.
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.CAMERA] != true) {
                Toast.makeText(this, getString(R.string.grant_camera_permission), Toast.LENGTH_LONG).show()
                finish()
                return@registerForActivityResult
            }
            if (result[Manifest.permission.RECORD_AUDIO] == false) {
                engine?.setMic(false)
                chipMic.alpha = 0.35f
            }
            startCamera()
        }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE

        bindViews()

        // Initialize dependencies BEFORE the UI strip reads lutProcessor.looks;
        // building the strip first crashed with UninitializedPropertyAccessException.
        stabilizer = Stabilizer(90, steadyEnabled = true)
        lutProcessor = LutProcessor(this)
        restoreUserLuts()
        lutIntensityPref = settingsPrefs.getFloat("lut_intensity", 0.9f)
        jpegQualityPref = settingsPrefs.getInt("jpeg_quality", 95)

        buildFilterStrip()

        val perms = mutableListOf(Manifest.permission.CAMERA)
        perms.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= 28) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (perms.any {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
        ) {
            permissionLauncher.launch(perms.toTypedArray())
        } else {
            startCamera()
        }
    }

    private fun bindViews() {
        previewView = findViewById(R.id.previewView)
        gridOverlay = findViewById(R.id.gridOverlay)
        timerCountdown = findViewById(R.id.timerCountdown)
        recordTimerText = findViewById(R.id.recordTimerText)
        chipQuality = findViewById(R.id.chipQuality)
        chipMic = findViewById(R.id.chipMic)
        chipTimer = findViewById(R.id.chipTimer)
        chipGrid = findViewById(R.id.chipGrid)
        chipSteady = findViewById(R.id.chipSteady)
        filterStrip = findViewById(R.id.filterStrip)
        btnFlash = findViewById(R.id.btnFlash)
        flashLabel = findViewById(R.id.flashLabel)
        shutterContainer = findViewById(R.id.shutterContainer)
        shutterInner = findViewById(R.id.shutterInner)
        modePhoto = findViewById(R.id.modePhoto)
        modeVideo = findViewById(R.id.modeVideo)
        focusRing = findViewById(R.id.focusRing)
        settingsPanel = findViewById(R.id.settingsPanel)
        chipSettings = findViewById(R.id.chipSettings)
        seekLutIntensity = findViewById(R.id.seekLutIntensity)
        labelLutIntensity = findViewById(R.id.labelLutIntensity)
        seekJpegQuality = findViewById(R.id.seekJpegQuality)
        labelJpegQuality = findViewById(R.id.labelJpegQuality)
        btnSettingsClose = findViewById(R.id.btnSettingsClose)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun startCamera() {
        stabilizer.start(getSystemService(SENSOR_SERVICE) as SensorManager)
        val holder = previewView.holder
        if (holder.surface == null) {
            holder.addCallback(surfaceReadyCallback)
        } else {
            createAndStartPipeline()
        }
        wireControls()
    }

    private fun createAndStartPipeline() {
        if (pipelineStarted || renderer != null) return
        pipelineStarted = true

        renderer = GlRenderer(this, previewView.holder, lutProcessor, stabilizer).also {
            it.listener = this
            it.setLutIntensity(lutIntensityPref)
            it.start()
        }

        engine = CameraEngine(this, renderer!!).also { engine ->
            engine.jpegQuality = jpegQualityPref
            engine.listener = object : CameraEngine.Listener {
                override fun onCameraOpened(lens: CameraEngine.Lens) {
                    renderer?.setMirror(lens == CameraEngine.Lens.FRONT)
                }

                override fun onCameraError(message: String) {
                    Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                }

                override fun onPhotoCaptureStarted() {
                    previewView.animate().alpha(0.6f).setDuration(80)
                        .withEndAction { previewView.animate().alpha(1f).setDuration(120).start() }
                        .start()
                }

                override fun onPhotoSaved(uri: Uri?) {
                    Toast.makeText(
                        this@MainActivity,
                        if (uri != null) getString(R.string.toast_photo_saved)
                        else getString(R.string.toast_capture_failed),
                        Toast.LENGTH_SHORT
                    ).show()
                }

                override fun onRecordStarted() {
                    isRecording = true
                    runOnUiThread { onRecordingStateChanged(true) }
                }

                override fun onRecordFinished(success: Boolean) {
                    isRecording = false
                    runOnUiThread {
                        onRecordingStateChanged(false)
                        Toast.makeText(
                            this@MainActivity,
                            if (success) getString(R.string.toast_video_saved)
                            else getString(R.string.toast_video_failed),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        engine?.open(CameraEngine.Lens.BACK)
    }

    override fun onCameraTextureReady(texture: SurfaceTexture) {
        // GL thread; engine open() was already invoked and will pick this up
        // through renderer.cameraSurfaceTexture() when building the session.
    }

    override fun onGlInitFailed(message: String) {
        runOnUiThread {
            Toast.makeText(this, "Inisialisasi grafis gagal: $message", Toast.LENGTH_LONG).show()
        }
    }

    override fun onPause() {
        super.onPause()
        stopRecordingTimer()
        engine?.close()
        stabilizer.stop()
        renderer?.release()
        renderer = null
        engine = null
        isRecording = false
        // Allow a clean restart when the app returns or the surface is recreated.
        pipelineStarted = false
        previewView.holder.removeCallback(surfaceReadyCallback)
    }

    override fun onResume() {
        super.onResume()
        if (allPermissionsGranted() && renderer == null) {
            stabilizer = Stabilizer(90, steadyOn)
            startCamera()
            setSteady(steadyOn)
        }
    }

    private fun allPermissionsGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    // --------------------------------------------------------------- controls

    private fun wireControls() {
        // Tap-to-focus + pinch zoom share the preview surface.
        val tapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (isRecording) return true
                    val w = previewView.width.coerceAtLeast(1)
                    val h = previewView.height.coerceAtLeast(1)
                    val nx = (e.x / w).coerceIn(0f, 1f)
                    val ny = (e.y / h).coerceIn(0f, 1f)
                    engine?.focusAt(nx, ny, renderer?.cropScale() ?: 1f)
                    showFocusRing(e.x, e.y)
                    return true
                }
            }
        )

        // Pinch zoom.
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                private var zoom = 1f
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    zoom = engine?.zoomRatio ?: 1f
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoom = (zoom * detector.scaleFactor).coerceIn(1f, 8f)
                    engine?.setZoomRatio(zoom)
                    return true
                }
            }
        )
        previewView.setOnTouchListener { _, event ->
            tapDetector.onTouchEvent(event)
            scaleDetector.onTouchEvent(event)
            true
        }

        // Mode switch.
        modePhoto.setOnClickListener { setMode(false) }
        modeVideo.setOnClickListener { setMode(true) }

        // Shutter.
        shutterContainer.setOnClickListener {
            if (isVideoMode) {
                if (isRecording) {
                    engine?.stopRecording()
                } else {
                    engine?.startRecording()
                }
            } else {
                val delay = timerValues[timerIndex]
                if (delay > 0) runCountdown(delay) { engine?.takePhoto() } else engine?.takePhoto()
            }
        }

        // Switch camera.
        findViewById<ImageView>(R.id.btnSwitch).setOnClickListener {
            engine?.switchLens(
                if (engine?.lens == CameraEngine.Lens.BACK) CameraEngine.Lens.FRONT
                else CameraEngine.Lens.BACK
            )
        }

        // Flash cycles off -> auto -> on.
        btnFlash.setOnClickListener {
            val next = when (engine?.flash) {
                CameraEngine.FlashMode.OFF -> CameraEngine.FlashMode.AUTO
                CameraEngine.FlashMode.AUTO -> CameraEngine.FlashMode.ON
                else -> CameraEngine.FlashMode.OFF
            }
            engine?.setFlash(next)
            btnFlash.setImageResource(
                when (next) {
                    CameraEngine.FlashMode.OFF -> R.drawable.ic_flash_off
                    else -> R.drawable.ic_flash_on
                }
            )
            flashLabel.text = when (next) {
                CameraEngine.FlashMode.OFF -> "OFF"
                CameraEngine.FlashMode.AUTO -> "AUTO"
                CameraEngine.FlashMode.ON -> "ON"
            }
        }

        // Timer chip.
        chipTimer.setOnClickListener {
            timerIndex = (timerIndex + 1) % timerValues.size
            chipTimer.text = when (timerIndex) {
                0 -> "OFF"
                1 -> "3s"
                else -> "10s"
            }
            chipTimer.setTextColor(
                if (timerIndex == 0) currentTextColorDefault()
                else ContextCompat.getColor(this, R.color.accent_orange)
            )
        }

        // Grid chip.
        chipGrid.setOnClickListener {
            gridOn = !gridOn
            gridOverlay.animate().alpha(if (gridOn) 0.45f else 0f).setDuration(150).start()
            chipGrid.setTextColor(
                if (gridOn) ContextCompat.getColor(this, R.color.accent_orange)
                else currentTextColorDefault()
            )
        }

        // Steady chip.
        chipSteady.setOnClickListener {
            setSteady(!steadyOn)
        }

        // Quality chip (video only).
        chipQuality.setOnClickListener {
            val next = when (engine?.quality) {
                CameraEngine.Quality.HD_30 -> CameraEngine.Quality.HD_60
                CameraEngine.Quality.HD_60 -> CameraEngine.Quality.UHD_30
                else -> CameraEngine.Quality.HD_30
            }
            engine?.setQuality(next)
            chipQuality.text = next.label.split(" · ").first()
        }

        // Mic chip.
        chipMic.setOnClickListener {
            val on = engine?.micEnabled ?: true
            engine?.setMic(!on)
            chipMic.text = if (on) "MIC OFF" else "MIC"
            chipMic.setTextColor(
                if (on) ContextCompat.getColor(this, R.color.accent_orange)
                else currentTextColorDefault()
            )
        }

        // Settings panel.
        chipSettings.setOnClickListener {
            settingsPanel.visibility =
                if (settingsPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        btnSettingsClose.setOnClickListener { settingsPanel.visibility = View.GONE }

        seekLutIntensity.progress = ((lutIntensityPref - 0.1f) / 0.9f * 90f).toInt()
        labelLutIntensity.text = "${(lutIntensityPref * 100).toInt()}%"
        seekLutIntensity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                lutIntensityPref = 0.1f + value / 90f * 0.9f
                labelLutIntensity.text = "${(lutIntensityPref * 100).toInt()}%"
                renderer?.setLutIntensity(lutIntensityPref)
                settingsPrefs.edit().putFloat("lut_intensity", lutIntensityPref).apply()
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })

        seekJpegQuality.progress = jpegQualityPref - 80
        labelJpegQuality.text = jpegQualityPref.toString()
        seekJpegQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                jpegQualityPref = (value + 80).coerceIn(80, 100)
                labelJpegQuality.text = jpegQualityPref.toString()
                engine?.setJpegQuality(jpegQualityPref)
                settingsPrefs.edit().putInt("jpeg_quality", jpegQualityPref).apply()
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
    }

    private fun currentTextColorDefault(): Int =
        ContextCompat.getColor(this, android.R.color.white)

    /** Animated ring at the tapped point (tap-to-focus feedback). */
    private fun showFocusRing(x: Float, y: Float) {
        focusRing.animate().cancel()
        val half = focusRing.layoutParams.width / 2f
        focusRing.translationX = x - half
        focusRing.translationY = y - half
        focusRing.alpha = 1f
        focusRing.scaleX = 1.35f
        focusRing.scaleY = 1.35f
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(180)
            .withEndAction {
                focusRing.animate().alpha(0f).setStartDelay(550).setDuration(220).start()
            }
            .start()
    }

    private fun setMode(video: Boolean) {
        if (isRecording) return
        isVideoMode = video
        engine?.setMode(if (video) CameraEngine.Mode.VIDEO else CameraEngine.Mode.PHOTO)
        modePhoto.setTextColor(
            if (video) currentTextColorDefault() else ContextCompat.getColor(this, R.color.accent_orange)
        )
        modeVideo.setTextColor(
            if (video) ContextCompat.getColor(this, R.color.accent_orange) else currentTextColorDefault()
        )
        val videoUiAlpha = if (video) 1f else 0f
        listOf(chipQuality, chipMic).forEach { it.animate().alpha(videoUiAlpha).setDuration(150).start() }
        if (video) {
            chipQuality.text = engine?.quality?.label?.split(" · ")?.first() ?: "1080p"
        }
        // Shutter look.
        shutterInner.setBackgroundResource(
            if (video) R.drawable.record_dot else R.drawable.shutter_inner
        )
        shutterContainer.setBackgroundResource(
            if (video) R.drawable.record_ring else R.drawable.shutter_bg
        )
    }

    private fun setSteady(on: Boolean) {
        steadyOn = on
        stabilizer.setSteadyEnabled(on)
        engine?.setSteady(on)
        chipSteady.text = getString(if (on) R.string.steady_on else R.string.steady_off)
        chipSteady.setTextColor(
            ContextCompat.getColor(
                this, if (on) R.color.accent_orange else android.R.color.white
            )
        )
    }

    private fun onRecordingStateChanged(recording: Boolean) {
        if (recording) {
            recordTimerText.alpha = 1f
            recordTimerText.setCompoundDrawablesWithIntrinsicBounds(R.drawable.record_dot_small, 0, 0, 0)
            recordStartMs = System.currentTimeMillis()
            mainHandler.post(recordTick)
            shutterInner.setBackgroundResource(R.drawable.stop_inner)
            listOf(chipQuality, chipMic, chipTimer, chipGrid).forEach {
                it.isEnabled = false
                it.animate().alpha(0.35f).setDuration(120).start()
            }
        } else {
            stopRecordingTimer()
            recordTimerText.alpha = 0f
            shutterInner.setBackgroundResource(
                if (isVideoMode) R.drawable.record_dot else R.drawable.shutter_inner
            )
            listOf(chipQuality, chipMic, chipTimer, chipGrid).forEach {
                it.isEnabled = true
                it.animate().alpha(1f).setDuration(120).start()
            }
            if (!isVideoMode) chipQuality.animate().alpha(0f).start()
        }
    }

    private fun stopRecordingTimer() {
        mainHandler.removeCallbacks(recordTick)
    }

    private fun runCountdown(seconds: Int, onFinished: () -> Unit) {
        var remaining = seconds
        timerCountdown.alpha = 1f
        timerCountdown.text = remaining.toString()
        val step = object : Runnable {
            override fun run() {
                remaining--
                if (remaining <= 0) {
                    timerCountdown.animate().alpha(0f).setDuration(150).start()
                    onFinished()
                } else {
                    timerCountdown.text = remaining.toString()
                    mainHandler.postDelayed(this, 1000)
                }
            }
        }
        mainHandler.postDelayed(step, 1000)
    }

    // ------------------------------------------------------------ filter strip

    private fun buildFilterStrip() {
        filterStrip.removeAllViews()
        val density = resources.displayMetrics.density
        lutProcessor.looks.forEach { look ->
            val chip = TextView(this).apply {
                text = look.label
                setTextColor(ContextCompat.getColor(context, android.R.color.white))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(
                    (20 * density).toInt(), (8 * density).toInt(),
                    (20 * density).toInt(), (8 * density).toInt()
                )
                background = ContextCompat.getDrawable(context, R.drawable.chip_bg)
                setOnClickListener {
                    selectLook(look.id)
                    // Highlight the tapped chip.
                    for (i in 0 until filterStrip.childCount) {
                        val child = filterStrip.getChildAt(i)
                        child.background = ContextCompat.getDrawable(
                            context,
                            if (child === this) R.drawable.chip_bg_selected else R.drawable.chip_bg
                        )
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginEnd = (10 * density).toInt()
            filterStrip.addView(chip, lp)
        }

        // Import chip: pick a .cube file and add it as a persistent look.
        val importChip = TextView(this).apply {
            text = "+"
            setTextColor(ContextCompat.getColor(context, R.color.accent_orange))
            textSize = 15f
            gravity = Gravity.CENTER
            minWidth = (44 * density).toInt()
            setPadding(
                (14 * density).toInt(), (8 * density).toInt(),
                (14 * density).toInt(), (8 * density).toInt()
            )
            background = ContextCompat.getDrawable(context, R.drawable.chip_bg)
            setOnClickListener { lutImportLauncher.launch(arrayOf("*/*")) }
        }
        val ilp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        ilp.marginEnd = (10 * density).toInt()
        filterStrip.addView(importChip, ilp)

        // Re-select the previously active look if it still exists.
        if (activeLookId != "original" && lutProcessor.findLook(activeLookId) != null) {
            highlightChip(activeLookId)
        }
    }

    private fun highlightChip(id: String) {
        // Chips are laid out in lutProcessor.looks order followed by user looks.
        val ids = lutProcessor.looks.map { it.id } + lutProcessor.userLooks.map { it.id }
        val index = ids.indexOf(id)
        if (index < 0 || index >= filterStrip.childCount) return
        for (i in 0 until filterStrip.childCount - 1) { // last child is the "+" chip
            val child = filterStrip.getChildAt(i)
            child.background = ContextCompat.getDrawable(
                this,
                if (i == index) R.drawable.chip_bg_selected else R.drawable.chip_bg
            )
        }
    }

    // ------------------------------------------------------------ LUT import

    private fun importLutFromUri(uri: android.net.Uri) {
        Thread {
            try {
                val name = queryDisplayName(uri) ?: "LUT"
                val safeName = name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim()
                    .ifEmpty { "LUT" }
                val dir = File(filesDir, "luts").apply { mkdirs() }
                var id = "user_" + safeName.lowercase().replace(' ', '_')
                var label = safeName
                // De-duplicate id/label with numeric suffixes.
                var n = 2
                while (lutProcessor.findLook(id) != null) {
                    id = "user_${safeName.lowercase().replace(' ', '_')}_$n"
                    label = "$safeName $n"
                    n++
                }
                val file = File(dir, "$id.cube")
                contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("Cannot open $uri")

                val look = com.steadymotion.camera.gl.LutProcessor.Look(id, label, "", file)
                lutProcessor.pack(look) // validate before registering
                lutProcessor.registerUserLook(look)
                persistUserLuts()
                packedLuts[id]?.let { renderer?.setLut(it) }
                runOnUiThread {
                    addUserLookChip(look)
                    selectLook(id)
                    Toast.makeText(this, "LUT '$label' ditambahkan", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "LUT import failed", e)
                runOnUiThread {
                    Toast.makeText(this, getString(R.string.toast_lut_error), Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun queryDisplayName(uri: android.net.Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            } ?: uri.lastPathSegment
        } catch (_: Exception) {
            null
        }
    }

    private fun addUserLookChip(look: LutProcessor.Look) {
        val density = resources.displayMetrics.density
        val chip = TextView(this).apply {
            text = look.label
            setTextColor(ContextCompat.getColor(context, android.R.color.white))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(
                (20 * density).toInt(), (8 * density).toInt(),
                (20 * density).toInt(), (8 * density).toInt()
            )
            background = ContextCompat.getDrawable(context, R.drawable.chip_bg)
            setOnClickListener {
                selectLook(look.id)
                highlightChip(look.id)
            }
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.marginEnd = (10 * density).toInt()
        // Insert before the trailing "+" chip.
        filterStrip.addView(chip, (filterStrip.childCount - 1).coerceAtLeast(0), lp)
    }

    private fun restoreUserLuts() {
        val json = lutPrefs.getString("looks", null) ?: return
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val file = File(obj.getString("file"))
                if (!file.exists()) continue
                val look = LutProcessor.Look(obj.getString("id"), obj.getString("label"), "", file)
                lutProcessor.registerUserLook(look)
            }
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "LUT registry restore failed", e)
        }
    }

    private fun persistUserLuts() {
        try {
            val arr = JSONArray()
            lutProcessor.userLooks.forEach { look ->
                look.userFile?.let { file ->
                    arr.put(JSONObject().apply {
                        put("id", look.id)
                        put("label", look.label)
                        put("file", file.absolutePath)
                    })
                }
            }
            lutPrefs.edit().putString("looks", arr.toString()).apply()
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "LUT registry save failed", e)
        }
    }

    private fun selectLook(id: String) {
        activeLookId = id
        val renderer = renderer ?: return
        if (id == "original") {
            renderer.clearLut()
            return
        }
        val cached = packedLuts[id]
        if (cached != null) {
            renderer.setLut(cached)
            return
        }
        val look = lutProcessor.findLook(id) ?: return
        Thread {
            try {
                val packed = lutProcessor.pack(look)
                packedLuts[id] = packed
                renderer.setLut(packed)
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "LUT load failed", e)
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.toast_lut_error),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }.start()
    }
}
