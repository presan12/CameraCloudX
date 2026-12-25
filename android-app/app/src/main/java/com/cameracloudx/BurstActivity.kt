package com.cameracloudx

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Fast RAW burst capture (step 2 of the burst plan).
 *
 * Tap the shutter:
 *   1. focus + exposure are measured and locked (AF trigger + AE precapture),
 *   2. N RAW frames are shot back to back with the SAME fixed exposure, ISO and white balance,
 *   3. the frames are written to Downloads/CameraCloudX/shot_<time>/frame_00.dng ... in the
 *      background (two at a time) while the live preview comes back immediately.
 *
 * Controls (tap a chip to cycle): EV compensation, longest allowed shutter, and ISO (auto or fixed).
 * There is no OIS on this phone, so long exposures blur; in auto ISO the shutter stops at the chosen
 * limit and the ISO is raised instead, up to the sensor's analog maximum.
 */
class BurstActivity : Activity() {
    companion object {
        private val COUNTS = intArrayOf(4, 8, 12)
        // Exposure compensation choices (EV), longest allowed shutter, and ISO (0 = automatic).
        private val EVS = floatArrayOf(-2f, -1.5f, -1f, -0.5f, 0f, 0.5f, 1f, 1.5f, 2f)
        private val SHUTTER_DENOMS = intArrayOf(100, 60, 40, 25, 15, 8)
        private val ISOS = intArrayOf(0, 100, 200, 400, 800, 1600)
        private const val READER_DEPTH = 12
    }

    private lateinit var root: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var shutter: TextView
    private lateinit var info: TextView
    private lateinit var countButton: TextView

    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var characteristics: CameraCharacteristics? = null
    private var previewSize = Size(1280, 720)
    private var rawSize = Size(0, 0)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var saver: ExecutorService? = null

    private val lock = Any()
    @Volatile private var latest: TotalCaptureResult? = null
    private val images = ArrayList<Image>()
    private val results = ArrayList<TotalCaptureResult>()
    @Volatile private var burstActive = false
    @Volatile private var busy = false
    private var opening = false
    private var countIndex = 1 // default 8
    private var evIndex = 4        // 0 EV
    private var shutterIndex = 2   // 1/40 s
    private var isoIndex = 0       // auto
    private lateinit var evChip: TextView
    private lateinit var shutterChip: TextView
    private lateinit var isoChip: TextView
    private var burstFailures = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        val prefs = getSharedPreferences("ccx_burst", MODE_PRIVATE)
        countIndex = prefs.getInt("count", countIndex).coerceIn(0, COUNTS.size - 1)
        evIndex = prefs.getInt("ev", evIndex).coerceIn(0, EVS.size - 1)
        shutterIndex = prefs.getInt("shutter", shutterIndex).coerceIn(0, SHUTTER_DENOMS.size - 1)
        isoIndex = prefs.getInt("iso", isoIndex).coerceIn(0, ISOS.size - 1)
        buildUi()
    }

    private fun savePrefs() {
        getSharedPreferences("ccx_burst", MODE_PRIVATE).edit()
            .putInt("count", countIndex).putInt("ev", evIndex)
            .putInt("shutter", shutterIndex).putInt("iso", isoIndex).apply()
    }

    private fun evText() = (if (EVS[evIndex] > 0) "+" else "") + (if (EVS[evIndex] % 1f == 0f) EVS[evIndex].toInt().toString() else EVS[evIndex].toString()) + " EV"
    private fun shutterText() = "max 1/${SHUTTER_DENOMS[shutterIndex]}"
    private fun isoText() = if (ISOS[isoIndex] == 0) "ISO auto" else "ISO ${ISOS[isoIndex]}"

    private fun burstCount() = COUNTS[countIndex]

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        textureView = TextureView(this)
        root.addView(textureView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        info = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(dp(16), dp(40), dp(16), dp(10))
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            text = "Starting camera…"
        }
        root.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        shutter = TextView(this).apply {
            gravity = Gravity.CENTER
            text = "BURST"
            setTextColor(Color.BLACK)
            textSize = 12f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(5), 0xFFE8546B.toInt())
            }
            isClickable = true
            setOnClickListener { startBurst() }
        }
        root.addView(shutter, FrameLayout.LayoutParams(dp(78), dp(78), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(48)
        })

        countButton = TextView(this).apply {
            text = "${burstCount()} frames"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setOnClickListener {
                if (!busy) {
                    countIndex = (countIndex + 1) % COUNTS.size
                    text = "${burstCount()} frames"
                    savePrefs()
                }
            }
        }
        root.addView(countButton, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = dp(62)
            rightMargin = dp(10)
        })

        fun chip(text: String, onTap: () -> Unit): TextView = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(0x99000000.toInt())
                setStroke(dp(1), 0x66FFFFFF)
                cornerRadius = dp(18).toFloat()
            }
            isClickable = true
            setOnClickListener { if (!busy) onTap() }
        }
        evChip = chip(evText()) {
            evIndex = (evIndex + 1) % EVS.size
            evChip.text = evText()
            savePrefs()
            handler?.post { startPreview() }
        }
        shutterChip = chip(shutterText()) {
            shutterIndex = (shutterIndex + 1) % SHUTTER_DENOMS.size
            shutterChip.text = shutterText()
            savePrefs()
        }
        isoChip = chip(isoText()) {
            isoIndex = (isoIndex + 1) % ISOS.size
            isoChip.text = isoText()
            savePrefs()
        }
        val chipRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val lp = { android.widget.LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(5); rightMargin = dp(5) } }
        chipRow.addView(evChip, lp())
        chipRow.addView(shutterChip, lp())
        chipRow.addView(isoChip, lp())
        root.addView(chipRow, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = dp(140) })

        val close = TextView(this).apply {
            text = "Close"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setOnClickListener { finish() }
        }
        root.addView(close, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
            bottomMargin = dp(62)
            leftMargin = dp(10)
        })
        setContentView(root)
    }

    // ------------------------------------------------------------ lifecycle

    override fun onResume() {
        super.onResume()
        thread = HandlerThread("ccx-burst-camera").also { it.start() }
        handler = Handler(thread!!.looper)
        saver = Executors.newFixedThreadPool(2)
        if (textureView.isAvailable) {
            startCameraFlow()
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = startCameraFlow()
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
    }

    override fun onPause() {
        closeCamera()
        thread?.quitSafely()
        thread = null
        handler = null
        // Let running saves finish; they hold their own image references.
        saver?.shutdown()
        saver = null
        super.onPause()
    }

    private fun startCameraFlow() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 9)
            return
        }
        openCamera()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 9) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (textureView.isAvailable) openCamera()
            } else {
                fail("Camera permission is needed.")
            }
        }
    }

    private fun fail(message: String) {
        mainHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            info.text = message
            shutter.visibility = View.GONE
        }
    }

    private fun say(text: String) {
        mainHandler.post { info.text = text }
    }

    // -------------------------------------------------------------- camera

    private fun openCamera() {
        if (opening || cameraDevice != null) return
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        var chosen: String? = null
        var chars: CameraCharacteristics? = null
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
                chosen = id
                chars = c
                break
            }
        }
        if (chosen == null || chars == null) {
            fail("This phone does not let apps capture RAW from the back camera.")
            return
        }
        characteristics = chars
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
        if (map == null || rawSizes == null || rawSizes.isEmpty()) {
            fail("RAW output is not available on this camera.")
            return
        }
        rawSize = rawSizes.maxByOrNull { it.width.toLong() * it.height } ?: rawSizes[0]

        val rawRatio = rawSize.width.toDouble() / rawSize.height
        val previews = map.getOutputSizes(SurfaceTexture::class.java).filter { it.width <= 1920 && it.height <= 1440 }
        previewSize = previews.filter { abs(it.width.toDouble() / it.height - rawRatio) < 0.02 }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: previews.maxByOrNull { it.width.toLong() * it.height }
            ?: Size(1280, 720)

        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val swap = sensorOrientation % 180 != 0
        val screenW = resources.displayMetrics.widthPixels
        val viewH = if (swap) (screenW * previewSize.width.toDouble() / previewSize.height).toInt()
        else (screenW * previewSize.height.toDouble() / previewSize.width).toInt()
        textureView.layoutParams = FrameLayout.LayoutParams(screenW, viewH, Gravity.CENTER)
        say("Ready · RAW ${rawSize.width}×${rawSize.height} · ${burstCount()}-frame burst")

        rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, READER_DEPTH).also { reader ->
            reader.setOnImageAvailableListener({ r ->
                val img = try { r.acquireNextImage() } catch (_: Exception) { null }
                if (img != null) {
                    var keep = false
                    synchronized(lock) {
                        if (burstActive) {
                            images.add(img)
                            keep = true
                        }
                    }
                    if (!keep) img.close()
                    checkBurstDone()
                }
            }, handler)
        }

        opening = true
        try {
            manager.openCamera(chosen, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    opening = false
                    cameraDevice = camera
                    createSession(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    opening = false
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    opening = false
                    camera.close()
                    cameraDevice = null
                    fail("Camera error ($error). Close other camera apps and try again.")
                }
            }, handler)
        } catch (e: SecurityException) {
            opening = false
            fail("Camera permission is needed.")
        } catch (e: CameraAccessException) {
            opening = false
            fail("Could not open the camera.")
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(camera: CameraDevice) {
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surface = Surface(texture)
        previewSurface = surface
        val reader = rawReader ?: return
        try {
            camera.createCaptureSession(listOf(surface, reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    startPreview()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    fail("This phone could not start RAW capture alongside the preview.")
                }
            }, handler)
        } catch (e: Exception) {
            fail("Could not start the camera session.")
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            latest = result
        }
    }

    private fun previewBuilder(camera: CameraDevice, surface: Surface): CaptureRequest.Builder {
        return camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            // Exposure compensation shows in the live preview and is baked into the measured exposure.
            val stepR = characteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            val step = if (stepR != null && stepR.denominator != 0) stepR.numerator.toDouble() / stepR.denominator else 0.1
            val range = characteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            var idx = Math.round(EVS[evIndex] / step).toInt()
            if (range != null) idx = idx.coerceIn(range.lower, range.upper)
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, idx)
        }
    }

    private fun startPreview() {
        val camera = cameraDevice ?: return
        val s = session ?: return
        val surface = previewSurface ?: return
        try {
            s.setRepeatingRequest(previewBuilder(camera, surface).build(), previewCallback, handler)
        } catch (e: Exception) {
            fail("Could not start the preview.")
        }
    }

    /** Release the focus lock and go back to continuous preview. */
    private fun resumePreview() {
        val camera = cameraDevice ?: return
        val s = session ?: return
        val surface = previewSurface ?: return
        try {
            val cancel = previewBuilder(camera, surface).apply {
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            }
            s.capture(cancel.build(), null, handler)
            s.setRepeatingRequest(previewBuilder(camera, surface).build(), previewCallback, handler)
        } catch (_: Exception) {
        }
    }

    // --------------------------------------------------------------- burst

    private fun startBurst() {
        if (busy) return
        val camera = cameraDevice ?: return
        val s = session ?: return
        val surface = previewSurface ?: return
        val h = handler ?: return
        busy = true
        mainHandler.post {
            shutter.alpha = 0.4f
            countButton.alpha = 0.4f
        }
        say("Focusing and measuring light…")
        try {
            val trigger = previewBuilder(camera, surface).apply {
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            }
            s.capture(trigger.build(), null, h)
        } catch (e: Exception) {
            endBurst("Could not start the burst: ${e.message}")
            return
        }
        val t0 = System.currentTimeMillis()
        val poll = object : Runnable {
            override fun run() {
                val elapsed = System.currentTimeMillis() - t0
                val r = latest
                val af = r?.get(CaptureResult.CONTROL_AF_STATE)
                val ae = r?.get(CaptureResult.CONTROL_AE_STATE)
                val afDone = af == null ||
                    af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                val aeDone = ae == null ||
                    ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                    ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                if ((elapsed > 300 && afDone && aeDone) || elapsed > 3000) {
                    fireBurst()
                } else {
                    h.postDelayed(this, 40)
                }
            }
        }
        h.postDelayed(poll, 150)
    }

    private fun fireBurst() {
        val camera = cameraDevice ?: run { endBurst("Camera closed."); return }
        val s = session ?: run { endBurst("Camera closed."); return }
        val reader = rawReader ?: run { endBurst("Camera closed."); return }
        val chars = characteristics ?: run { endBurst("Camera closed."); return }
        val h = handler ?: run { endBurst("Camera closed."); return }
        val n = burstCount()

        val r = latest
        val expoMeasured = r?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 20_000_000L
        val isoMeasured = r?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 200
        val expoRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val isoMin = isoRange?.lower ?: 50
        val isoMax = chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)
            ?.let { minOf(it, isoRange?.upper ?: it) } ?: (isoRange?.upper ?: 1600)

        val total = expoMeasured.toDouble() * isoMeasured
        val capNs = 1_000_000_000L / SHUTTER_DENOMS[shutterIndex]
        val fixedIso = ISOS[isoIndex]
        var expo: Long
        val iso: Int
        if (fixedIso > 0) {
            iso = fixedIso.coerceIn(isoMin, isoMax)
            expo = minOf((total / iso).toLong(), capNs)
        } else {
            expo = minOf(expoMeasured, capNs)
            iso = 0 // filled below
        }
        if (expoRange != null) expo = expo.coerceIn(expoRange.lower, expoRange.upper)
        val isoFinal = if (fixedIso > 0) iso else (total / expo).roundToInt().coerceIn(isoMin, isoMax)

        synchronized(lock) {
            images.clear()
            results.clear()
            burstActive = true
        }
        burstFailures = 0
        say("Shooting $n frames…  1/${(1e9 / expo).roundToInt()} s  ISO $isoFinal")

        try {
            val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, expo)
                set(CaptureRequest.SENSOR_SENSITIVITY, isoFinal)
                val shading = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
                if (shading != null && shading.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }
            }
            val requests = List(n) { b.build() }
            lastExposureNs = expo
            lastIso = isoFinal
            s.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    synchronized(lock) { results.add(result) }
                    checkBurstDone()
                }

                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    burstFailures++
                    checkBurstDone()
                }
            }, h)
            // Safety net: never hang if a frame goes missing.
            h.postDelayed({ if (burstActive) finishBurst() }, 6000L + (expo / 1_000_000L) * n)
        } catch (e: Exception) {
            synchronized(lock) { burstActive = false }
            endBurst("Burst failed: ${e.message}")
        }
    }

    @Volatile private var lastExposureNs = 0L
    @Volatile private var lastIso = 0

    private fun checkBurstDone() {
        val n = burstCount()
        val done: Boolean
        synchronized(lock) {
            done = burstActive && images.size >= n && results.size + burstFailures >= n
        }
        if (done) finishBurst()
    }

    /** All frames are in memory: bring the preview back and save in the background. */
    private fun finishBurst() {
        val frames = ArrayList<Image>()
        val res = ArrayList<TotalCaptureResult>()
        synchronized(lock) {
            if (!burstActive) return
            burstActive = false
            frames.addAll(images)
            res.addAll(results)
            images.clear()
            results.clear()
        }
        resumePreview()
        if (frames.isEmpty()) {
            endBurst("No frames were received.")
            return
        }
        frames.sortBy { it.timestamp }
        val chars = characteristics
        val pool = saver
        if (chars == null || pool == null) {
            frames.forEach { try { it.close() } catch (_: Exception) {} }
            endBurst("Could not save (camera closed).")
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val shot = "shot_$stamp"
        val total = frames.size
        val finished = AtomicInteger(0)
        val saved = AtomicInteger(0)
        val t0 = System.currentTimeMillis()
        say("Saving 0/$total…")
        for ((index, img) in frames.withIndex()) {
            val result = res.firstOrNull { it.get(CaptureResult.SENSOR_TIMESTAMP) == img.timestamp }
            try {
                pool.execute {
                    try {
                        if (result != null) {
                            val name = "frame_%02d.dng".format(index)
                            openOut(shot, name, "image/x-adobe-dng")?.use { out ->
                                val dng = DngCreator(chars, result)
                                try {
                                    dng.setOrientation(exifOrientation(chars))
                                    dng.writeImage(out, img)
                                } finally {
                                    dng.close()
                                }
                            }
                            saved.incrementAndGet()
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { img.close() } catch (_: Exception) {}
                        val d = finished.incrementAndGet()
                        if (d < total) {
                            say("Saving $d/$total…")
                        } else {
                            writeInfo(shot, saved.get(), total, System.currentTimeMillis() - t0)
                            val where = if (Build.VERSION.SDK_INT >= 29) "Downloads/CameraCloudX/$shot" else "app files/raw/$shot"
                            endBurst(if (saved.get() == total) "Saved $total frames to $where" else "Saved ${saved.get()} of $total frames to $where")
                        }
                    }
                }
            } catch (e: Exception) {
                // Pool was shut down (screen closed): drop the frame.
                try { img.close() } catch (_: Exception) {}
                if (finished.incrementAndGet() >= total) endBurst("Stopped before saving finished.")
            }
        }
    }

    private fun writeInfo(shot: String, saved: Int, total: Int, ms: Long) {
        try {
            openOut(shot, "shot_info.txt", "text/plain")?.use { out ->
                val text = "frames_saved=$saved\nframes_shot=$total\nexposure_ns=$lastExposureNs\niso=$lastIso\n" +
                    "raw_size=${rawSize.width}x${rawSize.height}\nsave_ms=$ms\n"
                out.write(text.toByteArray())
            }
        } catch (_: Exception) {
        }
    }

    private fun endBurst(message: String) {
        busy = false
        mainHandler.post {
            info.text = message
            shutter.alpha = 1f
            countButton.alpha = 1f
        }
    }

    // --------------------------------------------------------------- files

    private fun openOut(shot: String, name: String, mime: String): OutputStream? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CameraCloudX/" + shot)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            return contentResolver.openOutputStream(uri)
        }
        val dir = File(getExternalFilesDir(null), "raw/$shot").apply { mkdirs() }
        return FileOutputStream(File(dir, name))
    }

    @Suppress("DEPRECATION")
    private fun exifOrientation(chars: CameraCharacteristics): Int {
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val deviceRotation = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val degrees = (sensor - deviceRotation + 360) % 360
        return when (degrees) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }
    }

    private fun closeCamera() {
        synchronized(lock) {
            burstActive = false
            images.forEach { try { it.close() } catch (_: Exception) {} }
            images.clear()
            results.clear()
        }
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        // Do not close the reader while frames may still be saving; it is released with the activity.
        if (!busy) {
            try { rawReader?.close() } catch (_: Exception) {}
            rawReader = null
        }
        busy = false
        opening = false
    }

    override fun onDestroy() {
        try { rawReader?.close() } catch (_: Exception) {}
        rawReader = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
