package com.sourav.manualcam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.pm.ActivityInfo
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.display.DisplayManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    // ---- Views ----
    private lateinit var textureView: AutoFitTextureView
    private lateinit var seekIso: SeekBar
    private lateinit var seekShutter: SeekBar
    private lateinit var seekWb: SeekBar
    private lateinit var txtIso: TextView
    private lateinit var txtShutter: TextView
    private lateinit var txtWb: TextView
    private lateinit var txtTimer: TextView
    private lateinit var btnRecord: Button
    private lateinit var btnRes: Button
    private lateinit var btnFps: Button
    private lateinit var btnWbAuto: Button
    private lateinit var btnFlicker: Button
    private var mainsHz = 50              // 0 = anti-flicker off, else mains frequency (50 / 60)
    private lateinit var btnFocus: Button
    private lateinit var btnStream: Button
    private lateinit var btnMic: Button
    private lateinit var audioMeterBar: ProgressBar
    private lateinit var txtMicName: TextView
    private lateinit var audioManager: AudioManager
    private var audioInputs: List<AudioDeviceInfo> = emptyList()
    private var audioChoice = -1          // -1 = AUTO, otherwise AudioDeviceInfo.id
    private var usingSco = false
    private lateinit var txtStreamInfo: TextView
    private lateinit var streamInfoBar: View
    private lateinit var btnCopyUrl: Button

    // ---- Camera ----
    private lateinit var cameraManager: CameraManager
    private var cameraId = ""
    private lateinit var chars: CameraCharacteristics
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var targets: List<Surface> = emptyList()
    private var previewSurface: Surface? = null
    @Volatile private var opening = false

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // ---- Device capabilities ----
    private var sensorOrientation = 90
    private lateinit var isoRange: Range<Int>
    private lateinit var expRange: Range<Long>
    private var supportsManualWb = false
    private var afContinuousVideo = false
    private var canLockFocus = false
    private var activeArray: Rect? = null
    private var stabOffSupported = false
    private var awbModes: IntArray = intArrayOf()
    private var wbModel: WbModel? = null

    private var resolutions: List<Size> = emptyList()
    private lateinit var previewSize: Size

    // ---- Manual state ----
    private var isoValues: List<Int> = emptyList()
    private var shutterValues: List<Int> = emptyList()   // denominators, e.g. 60 => 1/60 s
    private var iso = 400
    private var shutterDen = 60
    private var kelvin = 5500
    private var awbAuto = true
    private var focusLocked = false
    private var lockedFocusDistance = 0f
    private var resIndex = 0
    private var fps = 30

    @Volatile private var lastAutoTransform: ColorSpaceTransform? = null
    @Volatile private var lastFocusDistance: Float? = null

    // ---- Recording ----
    private var recorder: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var currentUri: Uri? = null
    @Volatile private var isRecording = false
    private var recordStartMs = 0L

    // ---- Wi-Fi streaming (MJPEG over HTTP + web dashboard) ----
    private val hub = FrameHub()
    @Volatile private var mjpeg: MjpegSource? = null
    private var server: StreamServer? = null
    private var streamUrl: String? = null

    private val remote = object : RemoteControl {
        override fun stateJson(): JSONObject = remoteState()
        override fun apply(params: Map<String, String>): String? {
            mainHandler.post { applyRemote(params) }
            return null
        }
    }

    private val streamInfoRunnable = object : Runnable {
        override fun run() {
            updateStreamInfo()
            mainHandler.postDelayed(this, 1000)
        }
    }

    private val timerRunnable = object : Runnable {
        override fun run() {
            val s = (SystemClock.elapsedRealtime() - recordStartMs) / 1000
            txtTimer.text = String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
            mainHandler.postDelayed(this, 500)
        }
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            if (r.values.all { it }) {
                if (textureView.isAvailable) openCamera()
                startMeter()
            } else {
                toast("Camera and microphone permissions are required")
                finish()
            }
        }

    private val btPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) requestStartRecording() else toast("Bluetooth permission is needed to use a Bluetooth mic")
        }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            runOnUiThread { configureTransform() }
        }
    }

    // =====================================================================
    // Lifecycle
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let {
            it.hide(WindowInsetsCompat.Type.systemBars())
            it.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        textureView = findViewById(R.id.textureView)
        seekIso = findViewById(R.id.seekIso)
        seekShutter = findViewById(R.id.seekShutter)
        seekWb = findViewById(R.id.seekWb)
        txtIso = findViewById(R.id.txtIso)
        txtShutter = findViewById(R.id.txtShutter)
        txtWb = findViewById(R.id.txtWb)
        txtTimer = findViewById(R.id.txtTimer)
        btnRecord = findViewById(R.id.btnRecord)
        btnRes = findViewById(R.id.btnRes)
        btnFps = findViewById(R.id.btnFps)
        btnWbAuto = findViewById(R.id.btnWbAuto)
        btnFlicker = findViewById(R.id.btnFlicker)
        btnFocus = findViewById(R.id.btnFocus)
        btnStream = findViewById(R.id.btnStream)
        btnMic = findViewById(R.id.btnMic)
        audioMeterBar = findViewById(R.id.audioMeter)
        txtMicName = findViewById(R.id.txtMicName)
        txtStreamInfo = findViewById(R.id.txtStreamInfo)
        streamInfoBar = findViewById(R.id.streamInfoBar)
        btnCopyUrl = findViewById(R.id.btnCopyUrl)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (!selectCamera()) {
            toast("No back camera with manual sensor control found on this device")
            finish()
            return
        }

        mainsHz = loadMainsHz()
        setupControls()
        restoreSettings(savedInstanceState)
        refreshAudioInputs()
        textureView.surfaceTextureListener = surfaceListener
        textureView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> configureTransform() }
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
            .registerDisplayListener(displayListener, mainHandler)
        audioManager.registerAudioDeviceCallback(audioCallback, mainHandler)
        refreshAudioInputs()
        if (hasPermissions()) {
            if (textureView.isAvailable) openCamera()
        } else {
            permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    override fun onPause() {
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
            .unregisterDisplayListener(displayListener)
        audioManager.unregisterAudioDeviceCallback(audioCallback)
        if (isRecording) stopRecording(restartPreview = false)
        meter.stop()
        stopStreaming(rebuild = false)
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    private fun hasPermissions() =
        listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    // =====================================================================
    // Camera selection + capabilities
    // =====================================================================

    private fun selectCamera(): Boolean {
        for (id in cameraManager.cameraIdList) {
            val c = cameraManager.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) continue

            cameraId = id
            chars = c
            sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return false
            expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return false
            supportsManualWb =
                caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
            afContinuousVideo = (c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                ?: intArrayOf()).contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            activeArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            stabOffSupported = (c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                ?: intArrayOf()).contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            canLockFocus = (c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f
            wbModel = buildWbModel(c)

            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
            val recSizes = map.getOutputSizes(MediaRecorder::class.java) ?: return false
            val wanted = listOf(Size(1920, 1080), Size(3840, 2160))
            resolutions = wanted.filter { w -> recSizes.any { it.width == w.width && it.height == w.height } }
            if (resolutions.isEmpty()) {
                val fallback = recSizes.filter { it.width * 9 == it.height * 16 && it.width <= 1920 }
                    .maxByOrNull { it.width * it.height } ?: recSizes.first()
                resolutions = listOf(fallback)
            }
            resIndex = 0

            val texSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return false
            val v = resolutions[0]
            previewSize = texSizes
                .filter { it.width * v.height == it.height * v.width && it.width <= 1920 }
                .maxByOrNull { it.width } ?: v
            return true
        }
        return false
    }

    private val videoSize: Size get() = resolutions[resIndex]

    private fun availableFps(): List<Int> {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val minDur = try {
            map.getOutputMinFrameDuration(MediaRecorder::class.java, videoSize)
        } catch (e: Exception) { 0L }
        val maxFps = if (minDur > 0) 1e9 / minDur else 60.0
        return FPS_OPTIONS.filter { it <= maxFps + 0.5 }.ifEmpty { listOf(30) }
    }

    private fun allowedShutters(): List<Int> =
        ALL_SHUTTERS.filter { d ->
            // exposure must fit inside one frame, and inside the sensor's supported range
            d >= fps && (1e9 / d).toLong() in expRange.lower..expRange.upper
        }.ifEmpty { listOf(max(fps, 50)) }

    // =====================================================================
    // UI controls
    // =====================================================================

    private fun setupControls() {
        // ISO: 100..1200 in steps of 20 (includes 100/200/400/640/800/1000/1200)
        isoValues = generateSequence(100) { it + 20 }
            .takeWhile { it <= 1200 }
            .filter { it in isoRange.lower..isoRange.upper }
            .toList()
            .ifEmpty { listOf(isoRange.lower) }
        iso = isoValues.minByOrNull { abs(it - 400) }!!
        seekIso.max = isoValues.size - 1
        seekIso.progress = isoValues.indexOf(iso)

        // FPS / resolution
        fps = availableFps().let { if (30 in it) 30 else it.first() }

        // Shutter: start on the 180-degree rule (1/(2*fps)), nearest allowed
        rebuildShutterSlider(preferred = defaultShutter())

        // White balance 2500K..8000K in steps of 100K
        seekWb.max = (8000 - 2500) / 100
        seekWb.progress = (kelvin - 2500) / 100
        seekWb.isEnabled = false

        seekIso.setOnSeekBarChangeListener(simpleListener { p ->
            iso = isoValues[p]; refreshLabels(); updateRepeating()
        })
        seekShutter.setOnSeekBarChangeListener(simpleListener { p ->
            shutterDen = shutterValues[p]; refreshLabels(); updateRepeating()
        })
        seekWb.setOnSeekBarChangeListener(simpleListener { p ->
            kelvin = 2500 + p * 100; refreshLabels(); updateRepeating()
        })

        btnWbAuto.setOnClickListener {
            awbAuto = !awbAuto
            seekWb.isEnabled = !awbAuto
            refreshLabels(); updateRepeating()
        }

        btnFlicker.setOnClickListener {
            mainsHz = when (mainsHz) { 50 -> 60; 60 -> 0; else -> 50 }
            saveMainsHz()
            if (mainsHz != 0) {
                shutterDen = defaultShutter()
                seekShutter.progress = shutterValues.indexOf(shutterDen)
                val safe = safeShutters()
                toast(
                    "Anti-flicker for $mainsHz Hz mains: " +
                        (if (safe.isEmpty()) "no flicker-free shutter at this frame rate"
                        else safe.joinToString(" or ") { "1/$it" })
                )
            } else {
                toast("Anti-flicker off")
            }
            refreshLabels(); updateRepeating()
        }

        btnRes.setOnClickListener {
            if (isRecording) return@setOnClickListener
            resIndex = (resIndex + 1) % resolutions.size
            val opts = availableFps()
            if (fps !in opts) fps = opts.lastOrNull { it <= fps } ?: opts.first()
            rebuildShutterSlider(preferred = shutterDen)
            refreshLabels(); updateRepeating()
        }

        btnFps.setOnClickListener {
            if (isRecording) return@setOnClickListener
            val opts = availableFps()
            fps = opts[(opts.indexOf(fps) + 1) % opts.size]
            rebuildShutterSlider(preferred = shutterDen)
            refreshLabels(); updateRepeating()
        }

        btnFocus.isEnabled = canLockFocus
        btnFocus.setOnClickListener {
            if (!focusLocked) {
                val d = lastFocusDistance
                if (d == null) {
                    toast("Focus not ready yet")
                } else {
                    lockedFocusDistance = d
                    focusLocked = true
                }
            } else {
                focusLocked = false
            }
            refreshLabels(); updateRepeating()
        }

        btnRecord.setOnClickListener {
            if (isRecording) stopRecording(restartPreview = true) else requestStartRecording()
        }

        btnMic.setOnClickListener {
            if (!isRecording) cycleMic()
        }

        btnStream.setOnClickListener {
            if (mjpeg == null) startStreaming() else stopStreaming(rebuild = true)
        }

        btnCopyUrl.setOnClickListener {
            val u = streamUrl ?: return@setOnClickListener
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("ManualCam stream address", u))
            toast("Address copied")
        }

        refreshLabels()
    }

    private fun simpleListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(sb: SeekBar) {}
        override fun onStopTrackingTouch(sb: SeekBar) {}
    }

    // ---- anti-flicker: an exposure that is a whole number of light-flicker cycles never beats ----

    /** Mains lights flicker at twice the mains frequency (100 Hz on 50 Hz mains, 120 Hz on 60 Hz). */
    private fun flickerSafe(den: Int): Boolean = mainsHz == 0 || (2 * mainsHz) % den == 0

    private fun safeShutters(): List<Int> = shutterValues.filter { flickerSafe(it) }

    /** 180-degree rule, or the nearest flicker-free speed when anti-flicker is on. */
    private fun defaultShutter(): Int {
        val target = fps * 2
        if (mainsHz == 0) return target
        return allowedShutters().filter { flickerSafe(it) }.minByOrNull { abs(it - target) } ?: target
    }

    private fun defaultMainsHz(): Int {
        val sixty = setOf(
            "US", "CA", "MX", "BR", "CO", "VE", "PE", "EC", "CU", "DO", "GT", "HN", "SV", "NI",
            "CR", "PA", "PR", "JM", "TT", "PH", "KR", "TW", "SA"
        )
        return if (Locale.getDefault().country.uppercase(Locale.US) in sixty) 60 else 50
    }

    private fun loadMainsHz(): Int {
        val v = getSharedPreferences("manualcam", Context.MODE_PRIVATE).getInt("mainsHz", -1)
        return if (v == 0 || v == 50 || v == 60) v else defaultMainsHz()
    }

    private fun saveMainsHz() {
        getSharedPreferences("manualcam", Context.MODE_PRIVATE).edit().putInt("mainsHz", mainsHz).apply()
    }

    private fun rebuildShutterSlider(preferred: Int) {
        shutterValues = allowedShutters()
        shutterDen = shutterValues.minByOrNull { abs(it - preferred) }!!
        seekShutter.max = shutterValues.size - 1
        seekShutter.progress = shutterValues.indexOf(shutterDen)
    }

    private fun refreshLabels() {
        txtIso.text = iso.toString()
        txtShutter.text = "1/$shutterDen" + (if (!flickerSafe(shutterDen)) " \u26A0" else "")
        btnFlicker.text = if (mainsHz == 0) "FLK OFF" else "FLK $mainsHz"
        updateOrientationLock()
        txtWb.text = if (awbAuto) "AUTO" else "${kelvin}K"
        btnWbAuto.text = if (awbAuto) "MANUAL" else "AUTO"
        btnRes.text = if (videoSize.height >= 2160) "4K" else "${videoSize.height}p"
        btnFps.text = "$fps fps"
        btnFocus.text = if (focusLocked) "FOCUS LOCK" else "AUTO FOCUS"
        btnRes.isEnabled = !isRecording
        btnFps.isEnabled = !isRecording
        btnRecord.text = if (isRecording) "STOP" else "REC"
        btnStream.text = if (mjpeg != null) "LIVE" else "STREAM"
        btnStream.isEnabled = !isRecording
        val micNow = resolveMic()
        txtMicName.text = if (micNow != null) deviceLabel(micNow) else "Phone microphone"
        btnMic.text = if (audioChoice == -1) {
            "MIC AUTO" + (if (micNow != null) " - " + micShort(micNow) else "")
        } else {
            "MIC " + micShort(micNow)
        }
        btnMic.isEnabled = !isRecording
    }

    // =====================================================================
    // Camera open / session / repeating request
    // =====================================================================

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
            if (hasPermissions()) openCamera()
        }
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
            configureTransform()
        }
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (cameraDevice != null || opening) return
        opening = true
        configureTransform()
        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    opening = false
                    cameraDevice = device
                    startPreview()
                }
                override fun onDisconnected(device: CameraDevice) {
                    opening = false
                    device.close(); cameraDevice = null
                }
                override fun onError(device: CameraDevice, error: Int) {
                    opening = false
                    device.close(); cameraDevice = null
                    runOnUiThread { toast("Camera error $error") }
                }
            }, bgHandler)
        } catch (e: CameraAccessException) {
            opening = false
            toast("Cannot open camera")
        }
    }

    private fun closeSession() {
        try { session?.close() } catch (e: Exception) {}
        session = null
        targets = emptyList()
    }

    private fun closeCamera() {
        closeSession()
        try { cameraDevice?.close() } catch (e: Exception) {}
        cameraDevice = null
        opening = false
    }

    private fun startPreview(onReady: (() -> Unit)? = null) {
        val device = cameraDevice ?: return
        val tex = textureView.surfaceTexture ?: return
        closeSession()
        tex.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surface = Surface(tex)
        previewSurface = surface
        val surfaces = mutableListOf(surface)
        mjpeg?.let { surfaces.add(it.surface) }
        createSession(device, surfaces, onReady)
    }

    @Suppress("DEPRECATION")
    private fun createSession(device: CameraDevice, surfaces: List<Surface>, onReady: (() -> Unit)?) {
        try {
            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    targets = surfaces
                    updateRepeating()
                    onReady?.invoke()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    val extra = mjpeg?.surface
                    if (extra != null && surfaces.contains(extra)) {
                        // This phone can't combine the stream output with the current outputs
                        // (e.g. 4K recording + preview + stream). Drop the stream and carry on.
                        runOnUiThread {
                            toast("This phone can't stream in this mode - streaming stopped")
                            stopStreaming(rebuild = false, touchSession = false)
                        }
                        createSession(device, surfaces.filter { it !== extra }, onReady)
                    } else {
                        runOnUiThread { toast("Failed to configure camera session") }
                    }
                }
            }, bgHandler)
        } catch (e: Exception) {
            runOnUiThread { toast("Session error: ${e.message}") }
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
        ) {
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDistance = it }
            // Remember the device's own colour matrix while AWB is running; reused for manual WB.
            if (request.get(CaptureRequest.CONTROL_AWB_MODE) == CameraMetadata.CONTROL_AWB_MODE_AUTO) {
                result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { lastAutoTransform = it }
            }
        }
    }

    private fun updateRepeating() {
        val s = session ?: return
        val d = cameraDevice ?: return
        if (targets.isEmpty()) return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            targets.forEach { b.addTarget(it) }
            applyManualControls(b)
            s.setRepeatingRequest(b.build(), captureCallback, bgHandler)
        } catch (e: CameraAccessException) {
        } catch (e: IllegalStateException) {
        }
    }

    private fun cropRegion(): Rect? {
        val a = activeArray ?: return null
        val target = videoSize.width.toFloat() / videoSize.height
        val current = a.width().toFloat() / a.height()
        var w = a.width()
        var h = a.height()
        if (current > target) w = (h * target).toInt() else h = (w / target).toInt()
        w = w and 1.inv()
        h = h and 1.inv()
        val left = a.left + (a.width() - w) / 2
        val top = a.top + (a.height() - h) / 2
        return Rect(left, top, left + w, top + h)
    }

    private fun applyManualControls(b: CaptureRequest.Builder) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        // Centered crop with exactly the video aspect ratio (prevents stretched / squeezed output)
        cropRegion()?.let { b.set(CaptureRequest.SCALER_CROP_REGION, it) }

        // Electronic stabilization off: it warps/crops frames and can look skewed on pans
        if (stabOffSupported) {
            b.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }

        // Exposure: fully manual ISO + shutter + frame rate
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(isoRange.lower, isoRange.upper))
        b.set(
            CaptureRequest.SENSOR_EXPOSURE_TIME,
            (1e9 / shutterDen).toLong().coerceIn(expRange.lower, expRange.upper)
        )
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, (1e9 / fps).toLong())

        // Focus: continuous video AF, or locked at the distance captured when LOCK was pressed
        if (focusLocked && canLockFocus) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocusDistance)
        } else if (afContinuousVideo) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }

        // White balance
        if (awbAuto) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            return
        }
        val gains = if (supportsManualWb) kelvinToGains(kelvin) else null
        if (gains != null) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, gains)
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, lastAutoTransform ?: IDENTITY_TRANSFORM)
        } else {
            // Fallback for devices without manual post-processing: nearest AWB preset
            val preset = when {
                kelvin < 3200 -> CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT
                kelvin < 4500 -> CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT
                kelvin < 5800 -> CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT
                kelvin < 7000 -> CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                else -> CameraMetadata.CONTROL_AWB_MODE_SHADE
            }
            b.set(
                CaptureRequest.CONTROL_AWB_MODE,
                if (awbModes.contains(preset)) preset else CameraMetadata.CONTROL_AWB_MODE_AUTO
            )
        }
    }

    // =====================================================================
    // Kelvin -> sensor RGB gains (DNG-style, using the sensor's own calibration)
    // =====================================================================

    private class WbModel(val cm1: DoubleArray, val cm2: DoubleArray, val t1: Double, val t2: Double)

    private fun buildWbModel(c: CameraCharacteristics): WbModel? {
        val i1 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt() ?: return null
        val m1 = c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) ?: return null
        val i2 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: i1
        val m2 = c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2) ?: m1
        return WbModel(toDoubles(m1), toDoubles(m2), cctOfIlluminant(i1), cctOfIlluminant(i2))
    }

    private fun toDoubles(t: ColorSpaceTransform): DoubleArray {
        val r = Array(9) { Rational.ZERO }
        t.copyElements(r, 0)
        return DoubleArray(9) { r[it].toDouble() }
    }

    private fun cctOfIlluminant(code: Int): Double = when (code) {
        1, 4, 9 -> 5500.0
        2 -> 4200.0
        3 -> 2850.0
        10, 12 -> 6500.0
        11 -> 7500.0
        13 -> 5000.0
        14 -> 4150.0
        15 -> 3500.0
        17 -> 2856.0
        18 -> 4874.0
        19 -> 6774.0
        20 -> 5503.0
        21 -> 6504.0
        22 -> 7504.0
        23 -> 5003.0
        24 -> 3200.0
        else -> 6504.0
    }

    /** CIE xy chromaticity of a blackbody at temperature T (Kim et al. cubic spline). */
    private fun cctToXy(tIn: Double): Pair<Double, Double> {
        val t = tIn.coerceIn(1667.0, 25000.0)
        val t2 = t * t
        val t3 = t2 * t
        val x = if (t <= 4000.0)
            -0.2661239e9 / t3 - 0.2343589e6 / t2 + 0.8776956e3 / t + 0.179910
        else
            -3.0258469e9 / t3 + 2.1070379e6 / t2 + 0.2226347e3 / t + 0.240390
        val y = when {
            t <= 2222.0 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            t <= 4000.0 -> -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
        }
        return Pair(x, y)
    }

    private fun kelvinToGains(k: Int): RggbChannelVector? {
        val m = wbModel ?: return null
        val a = 1.0 / m.t1
        val b = 1.0 / m.t2
        val w = if (abs(a - b) < 1e-9) 1.0 else ((1.0 / k - b) / (a - b)).coerceIn(0.0, 1.0)
        val cm = DoubleArray(9) { w * m.cm1[it] + (1 - w) * m.cm2[it] }
        val (x, y) = cctToXy(k.toDouble())
        val bigX = x / y
        val bigY = 1.0
        val bigZ = (1 - x - y) / y
        val nR = cm[0] * bigX + cm[1] * bigY + cm[2] * bigZ
        val nG = cm[3] * bigX + cm[4] * bigY + cm[5] * bigZ
        val nB = cm[6] * bigX + cm[7] * bigY + cm[8] * bigZ
        if (nR <= 0 || nG <= 0 || nB <= 0) return null
        return RggbChannelVector((nG / nR).toFloat(), 1f, 1f, (nG / nB).toFloat())
    }

    // =====================================================================
    // Recording
    // =====================================================================

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation

    private fun setUpRecorder(useSelectedMic: Boolean = true) {
        val name = "ManualCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/ManualCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create output file")
        currentUri = uri
        pfd = contentResolver.openFileDescriptor(uri, "w")

        val rotDeg = when (displayRotation()) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val hint = (sensorOrientation - rotDeg + 360) % 360

        val size = videoSize
        var bitrate = if (size.height >= 2160) 100_000_000 else 40_000_000
        if (fps >= 50) bitrate = bitrate * 3 / 2

        val mic = if (useSelectedMic) resolveMic() else null
        val bt = mic != null && isBtMic(mic)
        val rates = mic?.sampleRates ?: IntArray(0)
        val audioRate = when {
            bt -> rates.maxOrNull() ?: 16000
            rates.isNotEmpty() && 48000 !in rates -> rates.maxOrNull() ?: 48000
            else -> 48000
        }

        val r = newRecorder()
        r.setAudioSource(MediaRecorder.AudioSource.MIC)
        if (mic != null) r.setPreferredDevice(mic)
        if (bt) {
            r.setAudioChannels(1)
        } else if (mic != null && isUsbMic(mic) && mic.channelCounts.contains(2)) {
            r.setAudioChannels(2)
        }
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setOutputFile(pfd!!.fileDescriptor)
        r.setVideoEncodingBitRate(bitrate)
        r.setVideoFrameRate(fps)
        r.setVideoSize(size.width, size.height)
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        r.setAudioEncodingBitRate(if (bt) 64_000 else 192_000)
        r.setAudioSamplingRate(audioRate)
        r.setOrientationHint(hint)
        r.prepare()
        recorder = r
    }

    @Suppress("DEPRECATION")
    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()

    private fun discardOutput() {
        try { recorder?.release() } catch (e: Exception) {}
        recorder = null
        try { pfd?.close() } catch (e: Exception) {}
        pfd = null
        currentUri?.let { try { contentResolver.delete(it, null, null) } catch (e: Exception) {} }
        currentUri = null
        releaseAudioRoute()
    }

    private fun startRecording() {
        val device = cameraDevice ?: return
        val tex = textureView.surfaceTexture ?: return
        meter.stop()                                  // free the mic input for MediaRecorder
        try {
            setUpRecorder()
        } catch (e: Exception) {
            discardOutput()
            var recovered = false
            if (resolveMic() != null) {
                toast("Selected mic failed (${e.message}) - using the phone mic instead")
                try {
                    setUpRecorder(useSelectedMic = false)
                    recovered = true
                } catch (e2: Exception) {
                    discardOutput()
                }
            }
            if (!recovered) {
                toast("Recorder setup failed: ${e.message}")
                startMeter()
                return
            }
        }
        closeSession()
        tex.setDefaultBufferSize(previewSize.width, previewSize.height)
        val preview = Surface(tex)
        previewSurface = preview
        val recSurface = recorder!!.surface

        val recSurfaces = mutableListOf(preview, recSurface)
        mjpeg?.let { recSurfaces.add(it.surface) }
        createSession(device, recSurfaces) {
            try {
                recorder?.start()
                isRecording = true
                val routed = recorder?.routedDevice
                if (routed != null) toast("Audio from: " + deviceLabel(routed))
                recordStartMs = SystemClock.elapsedRealtime()
                runOnUiThread {
                    refreshLabels()
                    mainHandler.post(timerRunnable)
                    mainHandler.post(recMeterRunnable)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("Could not start recording: ${e.message}")
                    discardOutput()
                    startPreview()
                    startMeter()
                }
            }
        }
    }

    private fun stopRecording(restartPreview: Boolean) {
        if (!isRecording) return
        isRecording = false
        mainHandler.removeCallbacks(timerRunnable)
        mainHandler.removeCallbacks(recMeterRunnable)
        txtTimer.text = "00:00"

        try { session?.stopRepeating(); session?.abortCaptures() } catch (e: Exception) {}

        var ok = true
        try { recorder?.stop() } catch (e: RuntimeException) { ok = false }  // e.g. recording too short
        try { recorder?.reset(); recorder?.release() } catch (e: Exception) {}
        recorder = null
        try { pfd?.close() } catch (e: Exception) {}
        pfd = null

        val uri = currentUri
        if (uri != null) {
            if (ok) {
                val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(uri, v, null, null)
                toast("Saved to Movies/ManualCam")
            } else {
                contentResolver.delete(uri, null, null)
                toast("Clip too short - discarded")
            }
        }
        currentUri = null
        releaseAudioRoute()
        refreshLabels()
        if (restartPreview) {
            startPreview()
            startMeter()
        }
    }

    // =====================================================================
    // Wi-Fi streaming + remote dashboard
    // =====================================================================

    private fun startStreaming() {
        if (mjpeg != null || isRecording || cameraDevice == null) return
        val ip = localIpv4()
        if (ip == null) {
            toast("Connect the phone to Wi-Fi (or turn on its hotspot) first")
            return
        }
        val size = pickStreamSize()
        if (size == null) {
            toast("No suitable stream size on this camera")
            return
        }
        val accessKey = Random.nextInt(100000, 1000000).toString()
        val page = try { assets.open("dashboard.html").use { it.readBytes() } } catch (e: Exception) {
            toast("dashboard.html missing from assets"); return
        }
        val srv = StreamServer(hub, remote, page, accessKey, contentResolver)
        if (!srv.start()) {
            toast("Could not open a network port")
            return
        }
        server = srv
        streamUrl = "http://$ip:${srv.port}/?key=$accessKey"
        mjpeg = MjpegSource(size.width, size.height, hub).also { it.rotation = streamRotation() }
        startPreview()                       // rebuild the session with the extra output
        refreshLabels()
        mainHandler.post(streamInfoRunnable)
    }

    /**
     * @param rebuild      rebuild the preview session without the stream output
     * @param touchSession false when the caller is already replacing the session itself
     */
    private fun stopStreaming(rebuild: Boolean, touchSession: Boolean = true) {
        val src = mjpeg
        if (src == null && server == null) return
        mainHandler.removeCallbacks(streamInfoRunnable)
        server?.stop(); server = null
        mjpeg = null
        streamUrl = null
        streamInfoBar.visibility = View.GONE
        if (!touchSession) {
            src?.close()
        } else if (rebuild && !isRecording && cameraDevice != null) {
            startPreview { src?.close() }    // close the reader only after the new session is live
        } else {
            closeSession()
            src?.close()
        }
        refreshLabels()
    }

    private fun updateStreamInfo() {
        val u = streamUrl ?: return
        streamInfoBar.visibility = View.VISIBLE
        txtStreamInfo.text = "Open on your PC:  $u\nviewers: ${hub.viewerCount}"
    }

    /** 1280-wide (or smaller) YUV size with the same aspect ratio as the video. */
    private fun pickStreamSize(): Size? {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: return null
        val v = videoSize
        return sizes.filter { it.width * v.height == it.height * v.width && it.width <= 1280 }
            .maxByOrNull { it.width }
            ?: sizes.filter { it.width <= 1280 }.maxByOrNull { it.width * it.height }
    }

    /** Clockwise degrees the raw frame must be turned to look upright (same rule as the recorder's orientation hint). */
    private fun streamRotation(): Int {
        val rotDeg = when (displayRotation()) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrientation - rotDeg + 360) % 360
    }

    private fun localIpv4(): String? {
        val all = try { NetworkInterface.getNetworkInterfaces()?.toList() } catch (e: Exception) { null }
            ?: return null
        val cands = all.filter { it.isUp && !it.isLoopback }.flatMap { ni ->
            ni.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress }
                .map { ni.name to (it.hostAddress ?: "") }
        }.filter { it.second.isNotEmpty() }
        return (cands.firstOrNull { it.first.startsWith("wlan") }
            ?: cands.firstOrNull { it.second.startsWith("192.168.") || it.second.startsWith("10.") || it.second.startsWith("172.") }
            ?: cands.firstOrNull())?.second
    }

    private fun remoteState(): JSONObject = JSONObject().apply {
        put("iso", iso)
        put("isoValues", JSONArray(isoValues))
        put("shutter", shutterDen)
        put("shutterValues", JSONArray(shutterValues))
        put("kelvin", kelvin)
        put("awbAuto", awbAuto)
        put("manualWb", supportsManualWb)
        put("focusLocked", focusLocked)
        put("canLockFocus", canLockFocus)
        put("fps", fps)
        put("fpsOptions", JSONArray(availableFps()))
        put("res", videoSize.height)
        put("resolutions", JSONArray(resolutions.map { it.height }))
        put("recording", isRecording)
        put("flicker", mainsHz)
        put("mic", resolveMic()?.let { deviceLabel(it) } ?: "Phone microphone")
        put("micLevel", micLevel)
        put("micLabel", resolveMic()?.let { deviceLabel(it) } ?: "Phone microphone (default)")
        put("micChoice", audioChoice)
        put("micOptions", JSONArray().also { arr ->
            audioInputs.forEach { arr.put(JSONObject().put("id", it.id).put("label", deviceLabel(it))) }
        })
        put("streamW", mjpeg?.width ?: 0)
        put("streamH", mjpeg?.height ?: 0)
    }

    /** Runs on the UI thread. Mirrors what the on-screen controls do. */
    private fun applyRemote(p: Map<String, String>) {
        p["iso"]?.toIntOrNull()?.let { v ->
            iso = isoValues.minByOrNull { abs(it - v) } ?: iso
            seekIso.progress = isoValues.indexOf(iso)
        }
        p["shutter"]?.toIntOrNull()?.let { v ->
            shutterDen = shutterValues.minByOrNull { abs(it - v) } ?: shutterDen
            seekShutter.progress = shutterValues.indexOf(shutterDen)
        }
        p["kelvin"]?.toIntOrNull()?.let { v ->
            kelvin = (v.coerceIn(2500, 8000) / 100) * 100
            seekWb.progress = (kelvin - 2500) / 100
        }
        p["awb"]?.let {
            awbAuto = it == "1"
            seekWb.isEnabled = !awbAuto
        }
        val focusCmd = p["focus"]
        if (focusCmd == "lock" && !focusLocked && canLockFocus) {
            val d = lastFocusDistance
            if (d != null) {
                lockedFocusDistance = d
                focusLocked = true
            }
        } else if (focusCmd == "auto") {
            focusLocked = false
        }
        if (!isRecording) {
            p["res"]?.toIntOrNull()?.let { h ->
                val idx = resolutions.indexOfFirst { it.height == h }
                if (idx >= 0) {
                    resIndex = idx
                    val opts = availableFps()
                    if (fps !in opts) fps = opts.lastOrNull { it <= fps } ?: opts.first()
                    rebuildShutterSlider(preferred = shutterDen)
                }
            }
            p["fps"]?.toIntOrNull()?.let { f ->
                if (f in availableFps()) {
                    fps = f
                    rebuildShutterSlider(preferred = shutterDen)
                }
            }
        }
        val micCmd = p["mic"]
        if (micCmd != null && !isRecording) {
            setMicChoice(if (micCmd == "auto") -1 else (micCmd.toIntOrNull() ?: -1))
        }
        p["flicker"]?.toIntOrNull()?.let { h ->
            if (h == 0 || h == 50 || h == 60) {
                mainsHz = h
                saveMainsHz()
                if (h != 0) {
                    shutterDen = defaultShutter()
                    seekShutter.progress = shutterValues.indexOf(shutterDen)
                }
            }
        }
        val recCmd = p["rec"]
        if (recCmd == "1" && !isRecording) {
            requestStartRecording()
        } else if (recCmd == "0" && isRecording) {
            stopRecording(restartPreview = true)
        }
        refreshLabels()
        updateRepeating()
    }

    // =====================================================================
    // Microphone selection (phone mic / USB receiver e.g. DJI Mic Mini / Bluetooth)
    // =====================================================================

    private val audioCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refreshAudioInputs()
            val usb = addedDevices.firstOrNull { it.isSource && isUsbMic(it) }
            if (usb != null) toast("Mic connected: " + deviceLabel(usb))
            val djiBt = addedDevices.firstOrNull { it.isSource && isBtMic(it) && looksLikeDji(it) }
            if (djiBt != null) toast("DJI mic found over Bluetooth - tap MIC to use it (the USB receiver sounds better)")
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refreshAudioInputs()
        }
    }

    private fun looksLikeDji(d: AudioDeviceInfo): Boolean {
        val n = d.productName?.toString().orEmpty()
        return n.contains("DJI", ignoreCase = true) || n.contains("Mic Mini", ignoreCase = true)
    }

    private fun isUsbMic(d: AudioDeviceInfo): Boolean =
        d.type == AudioDeviceInfo.TYPE_USB_DEVICE || d.type == AudioDeviceInfo.TYPE_USB_HEADSET

    private fun isBtMic(d: AudioDeviceInfo): Boolean =
        d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || d.type == AudioDeviceInfo.TYPE_BLE_HEADSET

    private fun deviceLabel(d: AudioDeviceInfo): String {
        val name = d.productName?.toString()?.trim().orEmpty()
        return when {
            isUsbMic(d) -> "USB: " + name.ifEmpty { "audio device" }
            isBtMic(d) -> "Bluetooth: " + name.ifEmpty { "headset mic" }
            d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
            else -> "Phone microphone"
        }
    }

    private fun micShort(d: AudioDeviceInfo?): String = when {
        d == null -> "PHONE"
        isUsbMic(d) -> "USB"
        isBtMic(d) -> "BT"
        d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED"
        else -> "PHONE"
    }

    private fun refreshAudioInputs() {
        val all = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter {
            isUsbMic(it) || isBtMic(it) ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
        }
        val builtin = all.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }.take(1)
        audioInputs = builtin + all.filter { it.type != AudioDeviceInfo.TYPE_BUILTIN_MIC }
        if (audioChoice != -1 && audioInputs.none { it.id == audioChoice }) audioChoice = -1
        runOnUiThread {
            refreshLabels()
            startMeter()
        }
    }

    /** AUTO = a USB mic if one is plugged in, otherwise the system default. */
    private fun resolveMic(): AudioDeviceInfo? {
        if (audioChoice != -1) return audioInputs.firstOrNull { it.id == audioChoice }
        return audioInputs.firstOrNull { isUsbMic(it) && looksLikeDji(it) }
            ?: audioInputs.firstOrNull { isUsbMic(it) }
    }

    private fun setMicChoice(id: Int) {
        audioChoice = id
        val m = resolveMic()
        toast("Mic: " + (if (m != null) deviceLabel(m) else "system default"))
        refreshLabels()
        startMeter()
    }

    private fun cycleMic() {
        val ids = listOf(-1) + audioInputs.map { it.id }
        setMicChoice(ids[(ids.indexOf(audioChoice) + 1) % ids.size])
    }

    /** Starts a recording; a Bluetooth mic needs its audio link opened (and a moment to connect) first. */
    private fun requestStartRecording() {
        val mic = resolveMic()
        if (mic != null && isBtMic(mic)) {
            if (Build.VERSION.SDK_INT >= 31 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) {
                btPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                return
            }
            routeBluetoothMic(mic)
            toast("Connecting Bluetooth mic...")
            mainHandler.postDelayed({ if (!isRecording) startRecording() }, 1500)
        } else {
            startRecording()
        }
    }

    @Suppress("DEPRECATION")
    private fun routeBluetoothMic(mic: AudioDeviceInfo) {
        if (Build.VERSION.SDK_INT >= 31) {
            val dev = audioManager.availableCommunicationDevices
                .firstOrNull { it.type == mic.type && it.address == mic.address }
            if (dev != null) {
                audioManager.setCommunicationDevice(dev)
                usingSco = true
            }
        } else {
            audioManager.startBluetoothSco()
            audioManager.isBluetoothScoOn = true
            usingSco = true
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseAudioRoute() {
        if (!usingSco) return
        usingSco = false
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
            }
        } catch (e: Exception) {
        }
    }

    // =====================================================================
    // Microphone level meter
    // =====================================================================

    @Volatile private var micLevel = 0
    private val meter = AudioMeter { level -> runOnUiThread { showLevel(level) } }

    private val recMeterRunnable = object : Runnable {
        override fun run() {
            val amp = try { recorder?.maxAmplitude ?: 0 } catch (e: Exception) { 0 }
            showLevel(AudioMeter.levelFromPeak(amp))
            if (isRecording) mainHandler.postDelayed(this, 80)
        }
    }

    /** Fast attack, slow release, like a real meter. */
    private fun showLevel(level: Int) {
        val shown = max(level, micLevel - 8)
        micLevel = shown
        audioMeterBar.progress = shown
    }

    /** Idle meter on the selected mic. A Bluetooth mic only opens while recording, so it is skipped. */
    private fun startMeter() {
        if (isRecording || !hasPermissions()) return
        val mic = resolveMic()
        if (mic != null && isBtMic(mic)) {
            meter.stop()
            return
        }
        meter.start(mic)
    }

    // =====================================================================
    // Orientation (portrait + landscape)
    // =====================================================================

    /** Free rotation while idle; frozen while recording or streaming (the file's orientation is fixed at start). */
    private fun updateOrientationLock() {
        val want = if (isRecording || mjpeg != null) ActivityInfo.SCREEN_ORIENTATION_LOCKED
        else ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        if (requestedOrientation != want) requestedOrientation = want
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("iso", iso)
        outState.putInt("shutter", shutterDen)
        outState.putInt("kelvin", kelvin)
        outState.putBoolean("awb", awbAuto)
        outState.putInt("fps", fps)
        outState.putInt("res", resIndex)
        outState.putInt("mic", audioChoice)
    }

    /** Rotating the phone recreates the screen; put the manual settings back as they were. */
    private fun restoreSettings(b: Bundle?) {
        if (b == null) return
        val r = b.getInt("res", -1)
        if (r in resolutions.indices) resIndex = r
        val f = b.getInt("fps", 0)
        if (f in availableFps()) fps = f
        iso = isoValues.minByOrNull { abs(it - b.getInt("iso", iso)) } ?: iso
        seekIso.progress = isoValues.indexOf(iso)
        rebuildShutterSlider(preferred = b.getInt("shutter", shutterDen))
        kelvin = b.getInt("kelvin", kelvin).coerceIn(2500, 8000)
        seekWb.progress = (kelvin - 2500) / 100
        awbAuto = b.getBoolean("awb", awbAuto)
        seekWb.isEnabled = !awbAuto
        audioChoice = b.getInt("mic", -1)
        refreshLabels()
    }

    // =====================================================================
    // Misc
    // =====================================================================

    /**
     * Camera2 delivers the preview upright for the phone's natural (portrait) orientation, and a
     * TextureView stretches that into whatever rectangle it has. In landscape that means a squashed,
     * sideways picture. Undo the stretch, rotate by +/-90 degrees, and fit (letterbox) so the whole
     * recorded frame is visible with the correct proportions.
     */
    private fun configureTransform() {
        val vw = textureView.width.toFloat()
        val vh = textureView.height.toFloat()
        if (vw == 0f || vh == 0f) return
        val pw = previewSize.width.toFloat()   // landscape buffer width  (e.g. 1920)
        val ph = previewSize.height.toFloat()  // landscape buffer height (e.g. 1080)
        val rotation = displayRotation()

        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, vw, vh)
        val bufferRect = RectF(0f, 0f, ph, pw)  // portrait-shaped, as the TextureView draws it
        val cx = viewRect.centerX()
        val cy = viewRect.centerY()

        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = minOf(vh / ph, vw / pw)
            matrix.postScale(scale, scale, cx, cy)
            matrix.postRotate(90f * (rotation - 2), cx, cy)
        } else {
            // Portrait: the preview arrives upright (ph wide x pw tall). Fit it without stretching.
            val aspect = ph / pw
            var fw = vw
            var fh = vw / aspect
            if (fh > vh) {
                fh = vh
                fw = vh * aspect
            }
            matrix.setScale(fw / vw, fh / vh, cx, cy)
            if (rotation == Surface.ROTATION_180) matrix.postRotate(180f, cx, cy)
        }
        textureView.setTransform(matrix)
        mjpeg?.rotation = streamRotation()
    }

    private fun startBackgroundThread() {
        bgThread = HandlerThread("CameraBackground").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
    }

    private fun stopBackgroundThread() {
        bgThread?.quitSafely()
        try { bgThread?.join() } catch (e: InterruptedException) {}
        bgThread = null
        bgHandler = null
    }

    private fun toast(msg: String) = runOnUiThread {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private val ALL_SHUTTERS = listOf(
            50, 60, 80, 100, 120, 160, 200, 250, 320, 400,
            500, 640, 800, 1000, 1250, 1600, 2000
        )
        private val FPS_OPTIONS = listOf(24, 25, 30, 60)
        private val IDENTITY_TRANSFORM = ColorSpaceTransform(
            intArrayOf(1, 1, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1, 0, 1, 0, 1, 1, 1)
        )
    }
}
