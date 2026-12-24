package com.cameracloudx

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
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
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Step 1 of the burst plan: measure what this phone's camera can really do.
 *
 *  - "Read camera limits" prints the Camera2 numbers that decide how fast and how
 *    deep a RAW burst can be (max RAW streams, pipeline depth, min frame duration...).
 *  - "Run burst test" fires locked-exposure RAW bursts of 4 / 8 / 12 frames and
 *    reports frames received, real frame rate, dropped frames and DNG write speed.
 *
 * Nothing is uploaded. The report can be copied and pasted into the chat.
 */
class DiagnosticActivity : Activity() {
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var specsButton: TextView
    private lateinit var burstButton: TextView
    private lateinit var copyButton: TextView

    private val report = StringBuilder()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var pending: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(9, 12, 24)
        window.navigationBarColor = Color.rgb(9, 12, 24)
        val t = HandlerThread("diag-camera")
        t.start()
        thread = t
        handler = Handler(t.looper)
        buildUi()
        log("Camera Cloud X diagnostics v1")
        log("Tap 1 first, then 2. Keep the phone still, camera pointing at a normal scene.")
        log("")
    }

    // ---------------------------------------------------------------- UI

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(9, 12, 24))
            setPadding(dp(16), dp(36), dp(16), dp(16))
        }
        root.addView(TextView(this).apply {
            text = "Camera diagnostics"
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        })

        specsButton = button("1.  Read camera limits", 0xFF7357FF.toInt(), 0xFF4B73F2.toInt()) {
            withCamera { readSpecs() }
        }
        burstButton = button("2.  Run burst test (4 / 8 / 12 RAW frames)", 0xFFE8546B.toInt(), 0xFFC23A8E.toInt()) {
            withCamera { runAllTests() }
        }
        copyButton = button("Copy report", 0xFF19A985.toInt(), 0xFF168DAD.toInt()) { copyReport() }
        root.addView(specsButton, buttonParams(14))
        root.addView(burstButton, buttonParams(10))
        root.addView(copyButton, buttonParams(10))

        logView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFE4E9F5.toInt())
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                setColor(0xFF11182A.toInt())
                cornerRadius = dp(14).toFloat()
            }
        }
        scroll = ScrollView(this)
        scroll.addView(logView)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(14) })
        setContentView(root)
    }

    private fun button(text: String, c1: Int, c2: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            isClickable = true
            isFocusable = true
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(c1, c2)).apply {
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun buttonParams(top: Int) = LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(top) }

    private fun setBusy(busy: Boolean) {
        runOnUiThread {
            specsButton.isEnabled = !busy
            burstButton.isEnabled = !busy
            specsButton.alpha = if (busy) 0.5f else 1f
            burstButton.alpha = if (busy) 0.5f else 1f
        }
    }

    private fun log(line: String) {
        synchronized(report) { report.append(line).append('\n') }
        runOnUiThread {
            logView.text = synchronized(report) { report.toString() }
            scroll.post { scroll.fullScroll(android.view.View.FOCUS_DOWN) }
        }
    }

    private fun copyReport() {
        val text = synchronized(report) { report.toString() }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("camera report", text))
        Toast.makeText(this, "Report copied", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------- permission

    private fun withCamera(action: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pending = action
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 21)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 21 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            pending?.invoke()
        } else {
            log("Camera permission was not granted.")
        }
        pending = null
    }

    // ---------------------------------------------------------- helpers

    private fun findRawCamera(): Pair<String, CameraCharacteristics>? {
        val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        for (id in mgr.cameraIdList) {
            val c = mgr.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) return Pair(id, c)
        }
        return null
    }

    private fun largestRaw(c: CameraCharacteristics): Size? {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(ImageFormat.RAW_SENSOR) ?: return null
        return sizes.maxByOrNull { it.width.toLong() * it.height }
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.1f", v)

    private fun fpsOf(durationNs: Long) = if (durationNs > 0) fmt(1e9 / durationNs) + " fps" else "n/a"

    // ------------------------------------------------------ 1. limits

    private fun readSpecs() {
        log("=== CAMERA LIMITS ===")
        try {
            val found = findRawCamera()
            if (found == null) {
                log("No back camera with RAW capability found.")
                return
            }
            val (id, c) = found
            log("camera id: $id")
            log("hardware level: ${c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)} (3 = LEVEL_3)")
            log("")
            log("REQUEST_MAX_NUM_OUTPUT_RAW: ${c.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_RAW)}")
            log("REQUEST_PIPELINE_MAX_DEPTH: ${c.get(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH)}")
            log("REQUEST_PARTIAL_RESULT_COUNT: ${c.get(CameraCharacteristics.REQUEST_PARTIAL_RESULT_COUNT)}")
            log("SENSOR_INFO_MAX_FRAME_DURATION: ${c.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)} ns")
            log("SENSOR_INFO_EXPOSURE_TIME_RANGE: ${c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)} ns")
            log("SENSOR_INFO_SENSITIVITY_RANGE (ISO): ${c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)}")
            log("SENSOR_MAX_ANALOG_SENSITIVITY: ${c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)}")
            log("SENSOR_INFO_WHITE_LEVEL: ${c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)}")
            log("SENSOR_INFO_ACTIVE_ARRAY_SIZE: ${c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)}")
            log("SENSOR_INFO_PIXEL_ARRAY_SIZE: ${c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)}")
            val ids = if (android.os.Build.VERSION.SDK_INT >= 28) c.physicalCameraIds else emptySet<String>()
            log("physical camera ids: ${if (ids.isEmpty()) "none (single sensor)" else ids.toString()}")
            log("")

            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                log("No stream configuration map.")
                return
            }
            log("-- RAW_SENSOR output sizes --")
            for (s in map.getOutputSizes(ImageFormat.RAW_SENSOR) ?: emptyArray()) {
                val d = map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, s)
                val st = map.getOutputStallDuration(ImageFormat.RAW_SENSOR, s)
                log("${s.width}x${s.height}: min frame ${fmt(d / 1e6)} ms (${fpsOf(d)}), stall ${fmt(st / 1e6)} ms")
            }
            val big = largestRaw(c)
            if (big != null) {
                log("")
                log("-- same size, other formats --")
                val yuv = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, big)
                val jpg = map.getOutputMinFrameDuration(ImageFormat.JPEG, big)
                val jstall = map.getOutputStallDuration(ImageFormat.JPEG, big)
                log("YUV_420_888 ${big.width}x${big.height}: min frame ${fmt(yuv / 1e6)} ms (${fpsOf(yuv)})")
                log("JPEG ${big.width}x${big.height}: min frame ${fmt(jpg / 1e6)} ms, stall ${fmt(jstall / 1e6)} ms")
            }
            log("")
            val memMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
            log("app heap limit: $memMb MB")
            log("")
        } catch (e: Exception) {
            log("Error: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ------------------------------------------------------- 2. burst

    private class TestState(val n: Int) {
        val held = ArrayList<Image>()
        val results = ArrayList<TotalCaptureResult>()
        val arrivals = ArrayList<Long>()
        var failures = 0
        var lost = 0
        var overflow = false
        var finished = false
        var startNs = 0L
        var camera: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
    }

    private fun runAllTests() {
        setBusy(true)
        log("=== BURST TEST ===")
        log("Exposure 10 ms, ISO 100, all auto modes off, RAW only, no preview.")
        log("(Frames will be dark or odd; only timing matters here.)")
        log("")
        val sizes = listOf(4, 8, 12)
        fun next(i: Int) {
            if (i >= sizes.size) {
                log("=== DONE. Tap 'Copy report' and paste it into the chat. ===")
                setBusy(false)
                return
            }
            runBurstTest(sizes[i]) { next(i + 1) }
        }
        next(0)
    }

    private fun runBurstTest(n: Int, onDone: () -> Unit) {
        val h = handler ?: return
        val found = findRawCamera()
        if (found == null) {
            log("No RAW camera.")
            onDone()
            return
        }
        val (id, c) = found
        val size = largestRaw(c)
        if (size == null) {
            log("No RAW size.")
            onDone()
            return
        }
        val st = TestState(n)
        val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        log("--- N=$n frames, ${size.width}x${size.height}, ImageReader maxImages=$n ---")

        fun finish(note: String?) {
            if (st.finished) return
            st.finished = true
            if (note != null) log("note: $note")
            log("images held: ${st.held.size}/$n   results: ${st.results.size}/$n   failed: ${st.failures}   buffers lost: ${st.lost}${if (st.overflow) "   (reader overflow!)" else ""}")

            val ts = st.results.mapNotNull { it.get(CaptureResult.SENSOR_TIMESTAMP) }.sorted()
            if (ts.size >= 2) {
                val deltas = ts.zipWithNext { a, b -> (b - a) / 1e6 }.sorted()
                val median = deltas[deltas.size / 2]
                log("sensor frame interval: median ${fmt(median)} ms (${fmt(1000.0 / median)} fps), min ${fmt(deltas.first())}, max ${fmt(deltas.last())}")
                log("burst of $n took ${fmt((ts.last() - ts.first()) / 1e6)} ms on the sensor")
            }
            if (st.arrivals.isNotEmpty()) {
                log("request -> last image delivered: ${fmt((st.arrivals.maxOrNull()!! - st.startNs) / 1e6)} ms")
            }
            val expo = st.results.firstOrNull()?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = st.results.firstOrNull()?.get(CaptureResult.SENSOR_SENSITIVITY)
            if (expo != null) log("actual exposure ${fmt(expo / 1e6)} ms, ISO $iso")

            // Time how long saving one DNG takes (this decides how soon the next shot can start).
            try {
                val img = st.held.firstOrNull()
                val res = (if (img != null) st.results.firstOrNull { it.get(CaptureResult.SENSOR_TIMESTAMP) == img.timestamp } else null)
                    ?: st.results.firstOrNull()
                if (img != null && res != null) {
                    val f = File(cacheDir, "diag_$n.dng")
                    val t0 = System.nanoTime()
                    val dng = DngCreator(c, res)
                    try {
                        FileOutputStream(f).use { out -> dng.writeImage(out, img) }
                    } finally {
                        dng.close()
                    }
                    val ms = (System.nanoTime() - t0) / 1e6
                    log("write 1 DNG: ${fmt(ms)} ms, ${f.length() / 1024 / 1024} MB  (all $n would take about ${fmt(ms * n)} ms)")
                    f.delete()
                }
            } catch (e: Exception) {
                log("DNG write test failed: ${e.javaClass.simpleName}: ${e.message}")
            }

            for (img in st.held) {
                try { img.close() } catch (_: Exception) { }
            }
            try { st.session?.close() } catch (_: Exception) { }
            try { st.camera?.close() } catch (_: Exception) { }
            try { st.reader?.close() } catch (_: Exception) { }
            log("")
            // Give the camera HAL a moment to release before the next test opens it.
            h.postDelayed({ onDone() }, 800)
        }

        fun checkDone() {
            if (st.results.size + st.failures >= n && st.held.size + st.lost >= n) finish(null)
        }

        try {
            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, n)
            st.reader = reader
            reader.setOnImageAvailableListener({ r ->
                try {
                    val img = r.acquireNextImage()
                    if (img != null) {
                        st.held.add(img)
                        st.arrivals.add(System.nanoTime())
                    }
                } catch (e: IllegalStateException) {
                    st.overflow = true
                }
                checkDone()
            }, h)

            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    st.results.add(result)
                    checkDone()
                }

                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    st.failures++
                    checkDone()
                }

                override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: android.view.Surface, frameNumber: Long) {
                    st.lost++
                    checkDone()
                }
            }

            val sessionCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    st.session = session
                    try {
                        val cam = st.camera ?: return
                        val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL)
                        b.addTarget(reader.surface)
                        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF)
                        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                        val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                        val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                        val expo = (expRange?.clamp(10_000_000L)) ?: 10_000_000L
                        val iso = (isoRange?.clamp(100)) ?: 100
                        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expo)
                        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                        val requests = List(n) { b.build() }
                        st.startNs = System.nanoTime()
                        session.captureBurst(requests, captureCallback, h)
                        h.postDelayed({ finish("timeout after 12 s") }, 12_000)
                    } catch (e: Exception) {
                        finish("capture error: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    finish("session configuration failed")
                }
            }

            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    st.camera = camera
                    try {
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(listOf(reader.surface), sessionCallback, h)
                    } catch (e: Exception) {
                        finish("createCaptureSession: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    st.camera = camera
                    finish("camera disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    st.camera = camera
                    finish("camera error code $error")
                }
            }, h)
        } catch (e: SecurityException) {
            finish("no camera permission")
        } catch (e: CameraAccessException) {
            finish("camera access: ${e.message}")
        } catch (e: Exception) {
            finish("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    override fun onDestroy() {
        thread?.quitSafely()
        super.onDestroy()
    }
}
