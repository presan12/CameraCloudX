package com.cameracloudx

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.widget.EditText
import org.json.JSONObject
import java.io.File
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import okhttp3.MediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class MainActivity : Activity() {
    companion object {
        private const val PREFS = "ccx"
        private const val PREF_URL = "server_url"
        private const val PICK_RAW_REQUEST = 100
        private const val CAPTURE_REQUEST = 101
        private const val MAX_UPLOAD_BYTES = 200L * 1024L * 1024L
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.MINUTES)
        .readTimeout(3, TimeUnit.MINUTES)
        .build()
    private val pingClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var statusText: TextView
    private lateinit var fileNameText: TextView
    private lateinit var chooseButton: TextView
    private lateinit var enhanceButton: TextView
    private lateinit var captureButton: TextView
    private lateinit var serverInput: EditText
    private lateinit var progressBar: ProgressBar
    private lateinit var progressLabel: TextView
    private lateinit var statusCard: LinearLayout
    private var selectedUri: Uri? = null
    private var isProcessing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(9, 12, 24)
        window.navigationBarColor = Color.rgb(9, 12, 24)
        window.decorView.systemUiVisibility = 0
        buildInterface()
    }

    private fun buildInterface() {
        val page = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(9, 12, 24))
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(30))
        }

        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brandMark = TextView(this).apply {
            text = "✦"
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(intArrayOf(Color.rgb(124, 92, 255), Color.rgb(52, 168, 255)), 16)
        }
        brandRow.addView(brandMark, LinearParams(dp(46), dp(46)))
        val brandText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        brandText.addView(label("CAMERA CLOUD X", 16f, Color.WHITE, true, 1.2f))
        brandText.addView(label("RAW PHOTO ENHANCEMENT", 9f, 0xFF929BB4.toInt(), true, 1.5f))
        brandRow.addView(brandText)
        content.addView(brandRow)

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(24), dp(22), dp(24))
            background = rounded(intArrayOf(Color.rgb(54, 45, 119), Color.rgb(25, 88, 133)), 26)
            elevation = dp(3).toFloat()
        }
        hero.addView(label("YOUR CLOUD DARKROOM", 10f, 0xFFD7D4FF.toInt(), true, 1.8f))
        val headline = label("Your RAW.\nReimagined.", 32f, Color.WHITE, true)
        headline.setPadding(0, dp(13), 0, dp(9))
        hero.addView(headline)
        hero.addView(label("Give your DNG photos a careful cloud-powered finish. Choose a RAW file and let Camera Cloud X do the rest.", 14f, 0xFFE0E8FA.toInt(), false))
        val cloudPill = TextView(this).apply {
            text = "☁  FULL-RESOLUTION CLOUD DEVELOPMENT  ·  HTTPS"
            textSize = 9f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = rounded(intArrayOf(0x443FFFFF, 0x223FFFFF), 40)
        }
        val pillParams = LinearParams(-2, -2).apply { topMargin = dp(20) }
        hero.addView(cloudPill, pillParams)
        val heroParams = LinearParams(-1, -2).apply { topMargin = dp(28) }
        content.addView(hero, heroParams)

        val sectionTitle = label("Start with a RAW photo", 19f, Color.WHITE, true)
        sectionTitle.setPadding(dp(2), dp(28), 0, dp(6))
        content.addView(sectionTitle)
        content.addView(label("Capture a RAW photo, or pick a .DNG file from your phone.", 13f, 0xFF929BB4.toInt(), false))

        val fileCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(17), dp(17), dp(17), dp(17))
            background = rounded(intArrayOf(0xFF151C30.toInt(), 0xFF11182A.toInt()), 20, 0xFF29334D.toInt())
        }
        val fileHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val rawIcon = TextView(this).apply {
            text = "DNG"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(0xFFDCD7FF.toInt())
            background = rounded(intArrayOf(0xFF393064.toInt(), 0xFF252B50.toInt()), 12)
        }
        fileHeader.addView(rawIcon, LinearParams(dp(48), dp(48)))
        val fileInfo = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        fileInfo.addView(label("RAW image", 14f, Color.WHITE, true))
        fileInfo.addView(label("DNG format · Up to 200 MB", 11f, 0xFF929BB4.toInt(), false))
        fileHeader.addView(fileInfo, LinearParams(0, -2, 1f))
        fileCard.addView(fileHeader)
        fileNameText = label("No photo selected yet", 12f, 0xFFAEB8CF.toInt(), false)
        fileNameText.setPadding(0, dp(15), 0, dp(4))
        fileCard.addView(fileNameText)
        val cardParams = LinearParams(-1, -2).apply { topMargin = dp(18) }
        content.addView(fileCard, cardParams)

        captureButton = actionButton("◉   Capture RAW photo", intArrayOf(0xFFE8546B.toInt(), 0xFFC23A8E.toInt()))
        captureButton.setOnClickListener {
            animateTap(it)
            startActivityForResult(Intent(this, CaptureActivity::class.java), CAPTURE_REQUEST)
        }
        content.addView(captureButton, LinearParams(-1, dp(56)).apply { topMargin = dp(16) })

        val burstButton = actionButton("◉◉   Burst capture (RAW)", intArrayOf(0xFFF08A3C.toInt(), 0xFFD9523A.toInt()))
        burstButton.setOnClickListener {
            animateTap(it)
            startActivity(Intent(this, BurstActivity::class.java))
        }
        content.addView(burstButton, LinearParams(-1, dp(56)).apply { topMargin = dp(11) })

        val diagButton = actionButton("⚙   Camera diagnostics", intArrayOf(0xFF2A3350.toInt(), 0xFF222B45.toInt()))
        diagButton.setOnClickListener {
            animateTap(it)
            startActivity(Intent(this, DiagnosticActivity::class.java))
        }
        content.addView(diagButton, LinearParams(-1, dp(48)).apply { topMargin = dp(11) })

        chooseButton = actionButton("＋   Choose RAW photo", intArrayOf(0xFF7357FF.toInt(), 0xFF4B73F2.toInt()))
        chooseButton.setOnClickListener { animateTap(it); openRawPicker() }
        val chooseParams = LinearParams(-1, dp(56)).apply { topMargin = dp(11) }
        content.addView(chooseButton, chooseParams)

        enhanceButton = actionButton("✦   Enhance in the cloud", intArrayOf(0xFF19A985.toInt(), 0xFF168DAD.toInt()))
        enhanceButton.alpha = 0.42f
        enhanceButton.isEnabled = false
        enhanceButton.setOnClickListener {
            animateTap(it)
            selectedUri?.let { uri -> uploadDng(uri) }
        }
        val enhanceParams = LinearParams(-1, dp(56)).apply { topMargin = dp(11) }
        content.addView(enhanceButton, enhanceParams)

        val serverCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(17), dp(14), dp(17), dp(14))
            background = rounded(intArrayOf(0xFF151C30.toInt(), 0xFF11182A.toInt()), 18, 0xFF29334D.toInt())
        }
        serverCard.addView(label("CLOUD SERVER ADDRESS", 10f, 0xFF929BB4.toInt(), true, 1.5f))
        serverInput = EditText(this).apply {
            hint = "https://yourname-cameracloudx.hf.space"
            setHintTextColor(0xFF69748F.toInt())
            setTextColor(Color.WHITE)
            textSize = 13f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            setText(getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_URL, "") ?: "")
        }
        serverCard.addView(serverInput, LinearParams(-1, -2))
        content.addView(serverCard, LinearParams(-1, -2).apply { topMargin = dp(20) })

        statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(17), dp(16), dp(17), dp(16))
            background = rounded(intArrayOf(0xFF151C30.toInt(), 0xFF11182A.toInt()), 18, 0xFF29334D.toInt())
        }
        val statusHeading = label("PROCESSING STATUS", 10f, 0xFF929BB4.toInt(), true, 1.5f)
        statusCard.addView(statusHeading)
        statusText = label("Ready when you are. Your original RAW file stays on your phone.", 13f, 0xFFE4E9F5.toInt(), false)
        statusText.setPadding(0, dp(8), 0, dp(10))
        statusCard.addView(statusText)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF8A76FF.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF303951.toInt())
            visibility = View.GONE
        }
        statusCard.addView(progressBar, LinearParams(-1, dp(5)))
        progressLabel = label("", 10f, 0xFF929BB4.toInt(), false)
        progressLabel.setPadding(0, dp(7), 0, 0)
        progressLabel.visibility = View.GONE
        statusCard.addView(progressLabel)
        val statusParams = LinearParams(-1, -2).apply { topMargin = dp(20) }
        content.addView(statusCard, statusParams)

        val footer = label("Made for mobile RAW photography  ·  Camera Cloud X 0.3", 10f, 0xFF69748F.toInt(), false)
        footer.gravity = Gravity.CENTER
        footer.setPadding(0, dp(24), 0, dp(6))
        content.addView(footer)

        page.addView(content)
        setContentView(page)
        animateEntrance(content)
    }

    private fun openRawPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/x-adobe-dng", "image/dng", "application/octet-stream"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, PICK_RAW_REQUEST)
    }

    @Deprecated("Kept for compatibility with this lightweight Android starter project.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri
        val name: String
        if (requestCode == CAPTURE_REQUEST) {
            val path = data?.getStringExtra("path") ?: return
            uri = Uri.fromFile(File(path))
            name = File(path).name
        } else if (requestCode == PICK_RAW_REQUEST) {
            uri = data?.data ?: return
            name = getDisplayName(uri) ?: "Selected RAW photo"
        } else return
        if (!name.lowercase().endsWith(".dng")) {
            showStatus("Please choose a genuine .DNG RAW file.", false)
            return
        }
        selectedUri = uri
        fileNameText.text = "Selected: $name"
        enhanceButton.isEnabled = true
        enhanceButton.alpha = 1f
        showStatus("Your RAW photo is ready. Tap Enhance when you're ready.", true)
        progressBar.visibility = View.GONE
        progressLabel.visibility = View.GONE
        enhanceButton.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).start()
    }

    private fun getDisplayName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index)
            }
        }
        return uri.lastPathSegment
    }

    private fun normalizedServerUrl(): String? {
        var url = serverInput.text.toString().trim()
        if (url.isEmpty()) return null
        if (!url.startsWith("https://")) return null
        if (!url.endsWith("/")) url += "/"
        return url
    }

    private fun sizeOf(uri: Uri): Long =
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L

    private fun ui(status: String? = null, label: String? = null, progress: Int? = null) {
        runOnUiThread {
            if (status != null) statusText.text = status
            if (label != null) progressLabel.text = label
            if (progress != null) progressBar.progress = progress
        }
    }

    private fun uploadDng(uri: Uri) {
        if (isProcessing) return
        val base = normalizedServerUrl()
        if (base == null) {
            showStatus("Enter your cloud server address first. It must start with https://", false)
            return
        }
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PREF_URL, base).apply()
        isProcessing = true
        setBusy(true)
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        progressLabel.visibility = View.VISIBLE
        progressLabel.text = "Preparing your RAW photo…"
        showStatus("Connecting to Camera Cloud X…", true)

        executor.execute {
            try {
                val size = sizeOf(uri)
                if (size <= 0) throw IOException("Could not read the selected file.")
                if (size > MAX_UPLOAD_BYTES) throw IOException("This file is larger than the 200 MB limit.")

                waitForServer(base)
                val jobId = submitJob(base, uri, size)
                waitForJob(base, jobId)
                saveResult(base, jobId)

                runOnUiThread {
                    progressBar.progress = 100
                    progressLabel.text = "Complete · 100%"
                    showStatus("Your enhanced photo is saved in Gallery → Pictures → CameraCloudX. Your original DNG is untouched.", true)
                    selectedUri = null
                    fileNameText.text = "Enhancement complete · Capture or choose another DNG"
                    isProcessing = false
                    setBusy(false)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    showStatus("Processing failed: ${e.message ?: "Please try again."}", false)
                    progressLabel.text = "You can retry when ready."
                    isProcessing = false
                    setBusy(false)
                }
            }
        }
    }

    /** Free cloud servers sleep when idle; poll /health until it answers. */
    private fun waitForServer(base: String) {
        val deadline = System.currentTimeMillis() + 5L * 60L * 1000L
        var first = true
        while (System.currentTimeMillis() < deadline) {
            try {
                pingClient.newCall(Request.Builder().url(base + "health").build()).execute().use {
                    if (it.isSuccessful) return
                }
            } catch (_: IOException) {
            }
            if (first) {
                ui(status = "Waking up the cloud server. This can take a minute or two the first time.", label = "Waiting for server…")
                first = false
            }
            Thread.sleep(4000)
        }
        throw IOException("The server did not respond. Check the address and that your Space is running.")
    }

    private fun submitJob(base: String, uri: Uri, size: Long): String {
        ui(status = "Sending your RAW photo securely to the cloud…", label = "Uploading · 0%", progress = 0)
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", "photo.dng", StreamBody(contentResolver, uri, size) { percent ->
                ui(label = "Uploading RAW photo · $percent%", progress = percent)
            })
            .build()
        return client.newCall(Request.Builder().url(base + "v1/jobs").post(body).build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw IOException("Server error ${r.code}: ${text.take(300)}")
            JSONObject(text).getString("job_id")
        }
    }

    private fun waitForJob(base: String, jobId: String) {
        ui(status = "Upload complete. Developing and enhancing your photo in the cloud…", label = "Processing in the cloud…", progress = 100)
        val deadline = System.currentTimeMillis() + 20L * 60L * 1000L
        var failures = 0
        while (System.currentTimeMillis() < deadline) {
            try {
                client.newCall(Request.Builder().url(base + "v1/jobs/" + jobId).build()).execute().use { r ->
                    val text = r.body?.string().orEmpty()
                    if (r.code == 404) throw IOException("The server restarted and lost the job. Please try again.")
                    if (!r.isSuccessful) throw IOException("Server error ${r.code}")
                    val json = JSONObject(text)
                    val state = json.getString("state")
                    if (state == "done") return
                    if (state == "error") throw IOException(json.optString("error", "Processing failed."))
                }
                failures = 0
            } catch (e: IOException) {
                if (e.message?.startsWith("The server restarted") == true) throw e
                failures++
                if (failures > 6) throw e
            }
            Thread.sleep(2000)
        }
        throw IOException("Processing took too long. Please try again.")
    }

    private fun saveResult(base: String, jobId: String) {
        ui(status = "Downloading your enhanced photo…", label = "Downloading…")
        client.newCall(Request.Builder().url(base + "v1/jobs/" + jobId + "/result").build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Server error ${r.code}")
            val input = r.body?.byteStream() ?: throw IOException("The server returned an empty image.")
            val fileName = "CameraCloudX_${System.currentTimeMillis()}.jpg"
            val savedUri = contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CameraCloudX")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            ) ?: throw IOException("Could not create the output image in Gallery.")
            try {
                var written = 0L
                contentResolver.openOutputStream(savedUri)?.use { out -> written = input.copyTo(out) }
                    ?: throw IOException("Could not save the enhanced image.")
                if (written <= 0L) throw IOException("The enhanced image is empty.")
                contentResolver.update(savedUri, ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }, null, null)
            } catch (e: Exception) {
                contentResolver.delete(savedUri, null, null)
                throw e
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        chooseButton.isEnabled = !busy
        captureButton.isEnabled = !busy
        chooseButton.alpha = if (busy) 0.55f else 1f
        captureButton.alpha = if (busy) 0.55f else 1f
        enhanceButton.isEnabled = !busy && selectedUri != null
        enhanceButton.alpha = if (!busy && selectedUri != null) 1f else if (busy) 0.55f else 0.42f
    }

    private fun showStatus(message: String, positive: Boolean) {
        statusText.text = message
        statusText.setTextColor(if (positive) 0xFFE4E9F5.toInt() else 0xFFFFB4B4.toInt())
    }

    private fun label(textValue: String, size: Float, color: Int, bold: Boolean = false, letterSpacing: Float = 0f): TextView {
        return TextView(this).apply {
            text = textValue
            textSize = size
            setTextColor(color)
            typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
            this.letterSpacing = letterSpacing
            includeFontPadding = true
        }
    }

    private fun actionButton(textValue: String, colors: IntArray): TextView {
        return TextView(this).apply {
            text = textValue
            textSize = 15f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            isClickable = true
            isFocusable = true
            background = rounded(colors, 17)
            elevation = dp(2).toFloat()
        }
    }

    private fun rounded(colors: IntArray, radius: Int, stroke: Int? = null): GradientDrawable {
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }
    }

    private fun animateEntrance(view: View) {
        view.alpha = 0f
        view.translationY = dp(18).toFloat()
        view.animate().alpha(1f).translationY(0f).setDuration(650)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    private fun animateTap(view: View) {
        view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }.start()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun LinearParams(width: Int, height: Int, weight: Float = 0f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(width, height, weight)

    /** Streams the file from storage so large DNGs never sit fully in phone RAM. */
    private class StreamBody(
        private val resolver: ContentResolver,
        private val uri: Uri,
        private val length: Long,
        private val onProgress: (Int) -> Unit
    ) : RequestBody() {
        override fun contentType(): MediaType = "application/octet-stream".toMediaType()
        override fun contentLength(): Long = length
        override fun writeTo(sink: BufferedSink) {
            val input = resolver.openInputStream(uri) ?: throw IOException("Could not read the selected file.")
            input.use {
                val buffer = ByteArray(64 * 1024)
                var sent = 0L
                var lastReported = -1
                while (true) {
                    val n = it.read(buffer)
                    if (n < 0) break
                    sink.write(buffer, 0, n)
                    sent += n
                    val percent = ((sent * 100L) / length).toInt().coerceIn(0, 100)
                    if (percent != lastReported) {
                        lastReported = percent
                        onProgress(percent)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }
}
