package com.cameracloudx

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Captures a full-resolution RAW (DNG) photo with Camera2 and returns its path
 * in the result Intent extra "path".
 */
class CaptureActivity : Activity() {
    private lateinit var textureView: TextureView
    private lateinit var shutter: TextView
    private lateinit var info: TextView
    private lateinit var root: FrameLayout

    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var characteristics: CameraCharacteristics? = null
    private var cameraId: String? = null
    private var previewSize = Size(1280, 720)
    private var rawSize = Size(0, 0)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val lock = Any()
    private var pendingResult: TotalCaptureResult? = null
    private var pendingImage: Image? = null
    private var capturing = false
    private var opening = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        buildUi()
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        textureView = TextureView(this)
        root.addView(textureView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        info = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(dp(16), dp(40), dp(16), dp(10))
            text = "Starting camera…"
        }
        root.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        shutter = TextView(this).apply {
            gravity = Gravity.CENTER
            text = "RAW"
            setTextColor(Color.BLACK)
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(5), 0xFF8A76FF.toInt())
            }
            isClickable = true
            setOnClickListener { takePicture() }
        }
        root.addView(shutter, FrameLayout.LayoutParams(dp(78), dp(78), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(48)
        })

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

    override fun onResume() {
        super.onResume()
        thread = HandlerThread("ccx-camera").also { it.start() }
        handler = Handler(thread!!.looper)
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
        super.onPause()
    }

    private fun startCameraFlow() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 7)
            return
        }
        openCamera()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (textureView.isAvailable) openCamera()
            } else {
                fail("Camera permission is needed to capture RAW photos.")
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
            fail("This phone does not let apps capture RAW from the back camera. Shoot DNG in your camera's Pro mode, then use Choose RAW photo.")
            return
        }
        cameraId = chosen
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
        val viewW = screenW
        val viewH = if (swap) (screenW * previewSize.width.toDouble() / previewSize.height).toInt()
        else (screenW * previewSize.height.toDouble() / previewSize.width).toInt()
        textureView.layoutParams = FrameLayout.LayoutParams(viewW, viewH, Gravity.CENTER)
        info.text = "RAW · ${rawSize.width}×${rawSize.height} · ${"%.1f".format(rawSize.width * rawSize.height / 1_000_000.0)} MP"

        rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).also { reader ->
            reader.setOnImageAvailableListener({ r ->
                val img = try { r.acquireNextImage() } catch (_: Exception) { null }
                if (img != null) {
                    synchronized(lock) {
                        pendingImage?.close()
                        pendingImage = img
                    }
                    tryFinish()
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
                    fail("Camera error ($error). Please close other camera apps and try again.")
                }
            }, handler)
        } catch (e: SecurityException) {
            opening = false
            fail("Camera permission is needed to capture RAW photos.")
        } catch (e: CameraAccessException) {
            opening = false
            fail("Could not open the camera.")
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(camera: CameraDevice) {
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val previewSurface = Surface(texture)
        val reader = rawReader ?: return
        try {
            camera.createCaptureSession(listOf(previewSurface, reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        }
                        s.setRepeatingRequest(req.build(), null, handler)
                    } catch (e: Exception) {
                        fail("Could not start the preview.")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    fail("This phone could not start RAW capture alongside the preview.")
                }
            }, handler)
        } catch (e: Exception) {
            fail("Could not start the camera session.")
        }
    }

    private fun takePicture() {
        val camera = cameraDevice ?: return
        val s = session ?: return
        val reader = rawReader ?: return
        val chars = characteristics ?: return
        if (capturing) return
        capturing = true
        shutter.alpha = 0.4f
        info.text = "Capturing RAW…"
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                val shadingModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
                if (shadingModes != null && shadingModes.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }
            }
            synchronized(lock) {
                pendingResult = null
                pendingImage?.close()
                pendingImage = null
            }
            s.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    synchronized(lock) { pendingResult = result }
                    tryFinish()
                }

                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    capturing = false
                    mainHandler.post {
                        shutter.alpha = 1f
                        Toast.makeText(this@CaptureActivity, "Capture failed. Please try again.", Toast.LENGTH_SHORT).show()
                    }
                }
            }, handler)
        } catch (e: Exception) {
            capturing = false
            shutter.alpha = 1f
            Toast.makeText(this, "Capture failed. Please try again.", Toast.LENGTH_SHORT).show()
        }
    }

    /** Called when either the image or the capture result arrives; writes the DNG once both are here. */
    private fun tryFinish() {
        val result: TotalCaptureResult
        val image: Image
        synchronized(lock) {
            val r = pendingResult
            val i = pendingImage
            if (r == null || i == null) return
            result = r
            image = i
            pendingResult = null
            pendingImage = null
        }
        val chars = characteristics
        if (chars == null) {
            image.close()
            return
        }
        try {
            val dir = File(getExternalFilesDir(null), "raw").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "IMG_$stamp.dng")
            DngCreator(chars, result).use { dng ->
                dng.setOrientation(exifOrientation(chars))
                FileOutputStream(file).use { out -> dng.writeImage(out, image) }
            }
            image.close()
            copyToDownloads(file)
            capturing = false
            mainHandler.post {
                setResult(RESULT_OK, Intent().putExtra("path", file.absolutePath))
                finish()
            }
        } catch (e: Exception) {
            image.close()
            capturing = false
            mainHandler.post {
                shutter.alpha = 1f
                info.text = "Could not save the RAW file."
                Toast.makeText(this, "Could not save the RAW file: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Keep a copy of the original DNG in Downloads/CameraCloudX (Android 10+). Best effort. */
    private fun copyToDownloads(file: File) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CameraCloudX")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
        } catch (_: Exception) {
        }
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
            90 -> 6   // ORIENTATION_ROTATE_90
            180 -> 3  // ORIENTATION_ROTATE_180
            270 -> 8  // ORIENTATION_ROTATE_270
            else -> 1 // ORIENTATION_NORMAL
        }
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { rawReader?.close() } catch (_: Exception) {}
        rawReader = null
        synchronized(lock) {
            pendingImage = null
            pendingResult = null
        }
        capturing = false
        opening = false
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
