package com.qualiguard.app

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MainActivity : AppCompatActivity() {

    private lateinit var viewFinder: PreviewView
    private lateinit var etDelay1: EditText
    private lateinit var etDelay2: EditText
    private lateinit var etDelay3: EditText
    private lateinit var etApiKey: EditText
    private lateinit var btnStart: Button
    private lateinit var btnReset: Button
    private lateinit var tvCountdown: TextView
    private lateinit var tvSession: TextView
    private lateinit var reportCard: LinearLayout
    private lateinit var tvFinalVerdict: TextView
    private lateinit var tvStructureResult: TextView
    private lateinit var img0: ImageView
    private lateinit var img1: ImageView
    private lateinit var img2: ImageView
    private lateinit var tvDebug: TextView

    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null

    private val executor = Executors.newSingleThreadExecutor()
    private val pool = Executors.newFixedThreadPool(6)
    private val capturedFrames = mutableListOf<Bitmap>()
    private var isRunning = false
    private var torchOn = false

    private lateinit var prefs: SharedPreferences
    private var tone: ToneGenerator? = null

    private companion object {
        const val PREFS = "qg_prefs"
        const val KEY_T1 = "t1"
        const val KEY_T2 = "t2"
        const val KEY_T3 = "t3"
        const val KEY_DELAY_CONFIG_VERSION = "shot_delay_config_version"
        const val DELAY_CONFIG_VERSION = 1
        const val KEY_GEMINI = "gemini_api_key"
        const val PRESET_GEMINI_API_KEY = "REPLACE_WITH_KEY"
        const val KEY_PASS = "passed"
        const val KEY_REJECT = "rejected"
        const val CAMERA_CODE = 101
        const val UPLOAD_MAX_DIM = 1600
        const val JPEG_QUALITY = 92
        const val GEMINI_MAX_DIM = 768
        const val GEMINI_JPEG_QUALITY = 85
        const val MIN_CONFIDENCE = 0.25f
        const val ROBO_CONF = 0.50f
        const val ROBO_DEFECT_CONF = 0.65f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)

        viewFinder = findViewById(R.id.viewFinder)
        etDelay1 = findViewById(R.id.etDelay1)
        etDelay2 = findViewById(R.id.etDelay2)
        etDelay3 = findViewById(R.id.etDelay3)
        etApiKey = findViewById(R.id.etGeminiKey)
        btnStart = findViewById(R.id.btnStart)
        btnStart.visibility = View.VISIBLE
        btnReset = findViewById(R.id.btnReset)
        tvCountdown = findViewById(R.id.tvCountdown)
        tvSession = findViewById(R.id.tvSession)
        reportCard = findViewById(R.id.reportCard)
        tvFinalVerdict = findViewById(R.id.tvFinalVerdict)
        tvStructureResult = findViewById(R.id.tvStructureResult)
        img0 = findViewById(R.id.img0)
        img1 = findViewById(R.id.img1)
        img2 = findViewById(R.id.img2)
        tvDebug = findViewById(R.id.tvDebug)

        restoreDelays()
        updateSessionCounter()

        try {
            tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
        } catch (_: Throwable) {
            tone = null
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), CAMERA_CODE)
        }

        btnStart.setOnClickListener {
            if (!isRunning) {
                Phase2Integration.onStartButtonClicked()
                startThreeShotSequence()
            }
        }
        btnReset.setOnClickListener { resetCounters() }

        val savedApiKey = getSavedGeminiApiKey()
        etApiKey.setText(savedApiKey)
        if (savedApiKey.isBlank()) showGeminiApiKeyDialog(required = true)
    }

    override fun onResume() {
        super.onResume()
        Phase2Integration.onResume(this)
    }

    override fun onPause() {
        super.onPause()
        saveDelays()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_CODE && grantResults.isNotEmpty() && grantResults.first() == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        }
    }

    // ------------------------------------------------------------- preferences

    private fun restoreDelays() {
        if (prefs.getInt(KEY_DELAY_CONFIG_VERSION, 0) < DELAY_CONFIG_VERSION) {
            prefs.edit()
                .putInt(KEY_T1, 2)
                .putInt(KEY_T2, 9)
                .putInt(KEY_T3, 12)
                .putInt(KEY_DELAY_CONFIG_VERSION, DELAY_CONFIG_VERSION)
                .apply()
        }
        etDelay1.setText(prefs.getInt(KEY_T1, 2).toString())
        etDelay2.setText(prefs.getInt(KEY_T2, 9).toString())
        etDelay3.setText(prefs.getInt(KEY_T3, 12).toString())
        etApiKey.setText(getSavedGeminiApiKey())
    }

    private fun saveDelays() {
        prefs.edit()
            .putInt(KEY_T1, etDelay1.text.toString().toIntOrNull() ?: 2)
            .putInt(KEY_T2, etDelay2.text.toString().toIntOrNull() ?: 9)
            .putInt(KEY_T3, etDelay3.text.toString().toIntOrNull() ?: 12)
            .putInt(KEY_DELAY_CONFIG_VERSION, DELAY_CONFIG_VERSION)
            .apply()
    }

    private fun getSavedGeminiApiKey(): String {
        val saved = prefs.getString(KEY_GEMINI, null).orEmpty().trim()
        if (saved.isNotBlank() && saved != PRESET_GEMINI_API_KEY) return saved

        val legacyKeys = prefs.all.entries.filter { (key, value) ->
            key != KEY_GEMINI && value is String &&
                value.trim().isNotBlank() && value.trim() != PRESET_GEMINI_API_KEY
        }
        val legacyEntry = legacyKeys.singleOrNull() ?: return ""
        val legacyKey = legacyEntry.key
        val legacyValue = (legacyEntry.value as? String)?.trim().orEmpty()
        if (legacyValue.isBlank()) return ""
        if (prefs.edit().putString(KEY_GEMINI, legacyValue).remove(legacyKey).commit()) {
            return legacyValue
        }
        return legacyValue
    }

    fun showGeminiApiKeyDialog(required: Boolean = false) {
        val input = EditText(this).apply {
            hint = "Paste your Gemini API key"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(getSavedGeminiApiKey())
            setSelection(text.length)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gemini_key_dialog_title))
            .setView(input)
            .setPositiveButton(R.string.save, null)
            .apply {
                if (!required) setNegativeButton(R.string.cancel, null)
            }
            .create()
        dialog.setCancelable(!required)
        dialog.setCanceledOnTouchOutside(!required)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val apiKey = input.text.toString().trim()
                if (apiKey.isBlank() || apiKey == PRESET_GEMINI_API_KEY) {
                    input.error = getString(R.string.gemini_key_required)
                    return@setOnClickListener
                }
                if (!prefs.edit().putString(KEY_GEMINI, apiKey).commit()) {
                    input.error = getString(R.string.gemini_key_save_failed)
                    return@setOnClickListener
                }
                etApiKey.setText(apiKey)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun updateSessionCounter() {
        val passed = prefs.getInt(KEY_PASS, 0)
        val rejected = prefs.getInt(KEY_REJECT, 0)
        tvSession.text = "Passed: $passed  |  Rejected: $rejected"
    }

    private fun resetCounters() {
        prefs.edit().putInt(KEY_PASS, 0).putInt(KEY_REJECT, 0).apply()
        updateSessionCounter()
        vibrate(40)
        beep(80)
    }

    // ------------------------------------------------------------------ camera

    private fun startCamera() {
        try {
            val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
            cameraProviderFuture.addListener({
                try {
                    val cameraProvider = cameraProviderFuture.get()
                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(viewFinder.surfaceProvider)
                    }
                    imageCapture = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                        .build()

                    cameraProvider.unbindAll()
                    val bound = cameraProvider.bindToLifecycle(
                        this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture
                    )
                    camera = bound

                    try {
                        val minZoom = bound.cameraInfo.zoomState.value?.minZoomRatio ?: 1.0f
                        bound.cameraControl.setZoomRatio(minZoom)
                    } catch (_: Throwable) {
                    }
                    applyTorch()
                } catch (t: Throwable) {
                    Toast.makeText(this, "Camera unavailable: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (t: Throwable) {
            Toast.makeText(this, "Camera unavailable: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setTorch(enabled: Boolean) {
        torchOn = enabled
        applyTorch()
    }

    private fun applyTorch() {
        try {
            camera?.cameraControl?.enableTorch(torchOn)
        } catch (_: Throwable) {
        }
    }

    // --------------------------------------------------------------- feedback

    private fun beep(durationMs: Int) {
        try {
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP, durationMs)
        } catch (_: Throwable) {
        }
    }

    private fun vibrate(ms: Long) {
        try {
            val vib: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(ms)
            }
        } catch (_: Throwable) {
        }
    }

    // --------------------------------------------------------------- sequence

    private fun startThreeShotSequence() {
        saveDelays()

        val d1 = (etDelay1.text.toString().toLongOrNull() ?: 2L).coerceAtLeast(1L)
        val d2 = (etDelay2.text.toString().toLongOrNull() ?: 9L).coerceAtLeast(1L)
        val d3 = (etDelay3.text.toString().toLongOrNull() ?: 12L).coerceAtLeast(1L)

        isRunning = true
        btnStart.isEnabled = false
        capturedFrames.forEach { it.recycle() }
        capturedFrames.clear()
        reportCard.visibility = View.GONE
        tvCountdown.visibility = View.VISIBLE
        setTorch(true)

        runStepTimer(1, d1) {
            takePhoto {
                runStepTimer(2, d2) {
                    takePhoto {
                        runStepTimer(3, d3) {
                            takePhoto {
                                tvCountdown.text = "Analyzing 3 Angles via Hybrid Dual-AI..."
                                analyzeHybrid()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun runStepTimer(shotNum: Int, seconds: Long, onDone: () -> Unit) {
        object : CountDownTimer(seconds * 1000, 250) {
            override fun onTick(millisUntilFinished: Long) {
                val secLeft = (millisUntilFinished / 1000) + 1
                tvCountdown.text = "Capturing Angle $shotNum/3 in ${secLeft}s..."
            }

            override fun onFinish() {
                onDone()
            }
        }.start()
    }

    private fun takePhoto(onCaptured: () -> Unit) {
        val capture = imageCapture ?: run { onCaptured(); return }
        try {
            capture.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bmp = imageProxyToUprightBitmap(image)
                    image.close()
                    if (bmp != null) {
                        capturedFrames.add(bmp)
                        beep(100)
                        vibrate(50)
                    }
                    onCaptured()
                }

                override fun onError(exception: ImageCaptureException) {
                    onCaptured()
                }
            })
        } catch (t: Throwable) {
            onCaptured()
        }
    }

    private fun imageProxyToUprightBitmap(image: ImageProxy): Bitmap? {
        return try {
            val buffer = image.planes.first().buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val rot = image.imageInfo.rotationDegrees.toFloat()
            if (rot == 0f) {
                raw
            } else {
                val matrix = Matrix().apply { postRotate(rot) }
                val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                if (upright != raw) raw.recycle()
                upright
            }
        } catch (t: Throwable) {
            null
        }
    }

    // --------------------------------------------------------------- analysis

    private fun analyzeHybrid() {
        executor.execute {
            if (capturedFrames.isEmpty()) {
                finishOnUi(
                    "REJECT",
                    "Classification: no_carton\nNo Carton Detected in Frame\nUnable to capture usable frames. Check the camera and upstream carton flow.",
                    R.drawable.bg_badge_reject,
                    mutableListOf()
                )
                runOnUiThread {
                    prefs.edit().putInt(KEY_REJECT, prefs.getInt(KEY_REJECT, 0) + 1).apply()
                    updateSessionCounter()
                }
                return@execute
            }

            // One high-res upright frame per angle for Roboflow, plus a lighter payload for Gemini.
            val frames = mutableListOf<Bitmap>()
            val geminiList = mutableListOf<ByteArray>()
            for (frame in capturedFrames) {
                val scaled = resizeForUpload(frame)
                frames.add(scaled)
                if (scaled !== frame) frame.recycle()

                val small = resizeForUpload(scaled, GEMINI_MAX_DIM)
                geminiList.add(small.toJpegBytes(GEMINI_JPEG_QUALITY))
                if (small !== scaled) small.recycle()
            }
            capturedFrames.clear()

            val geminiFailed = AtomicBoolean(false)
            val geminiError = AtomicReference<String?>(null)

            // Stage 1 (Roboflow): per-angle bounding-box localization, run in parallel.
            val roboFutures = frames.map { bmp ->
                val bytes = bmp.toJpegBytes()
                pool.submit(Callable<List<Prediction>> {
                    try {
                        RoboflowClient.detect(bytes)
                    } catch (t: Throwable) {
                        emptyList()
                    }
                })
            }

            // Stage 2 (Gemini): single multi-angle vision request, parallel to Stage 1.
            val geminiApiKey = getSavedGeminiApiKey()
            val geminiFuture = pool.submit(Callable<GeminiVerdict?> {
                try {
                    if (geminiApiKey.isBlank()) {
                        geminiFailed.set(true)
                        geminiError.set("Missing Gemini API key")
                        null
                    } else {
                        GeminiClient.inspect(geminiList, geminiApiKey)
                    }
                } catch (t: Throwable) {
                    geminiFailed.set(true)
                    geminiError.set(t.message ?: t.toString())
                    null
                }
            })

            // ---- Stage 1: collect boxes and annotate the 3 thumbnails.
            val annotatedList = mutableListOf<Bitmap>()
            val debugParts = mutableListOf<String>()
            var roboHoleHigh = false
            var roboDeformedHigh = false
            var roboNoStrawHigh = false
            var roboCartonDetected = false
            var roboGoodAngles = 0

            for ((index, future) in roboFutures.withIndex()) {
                val preds = try { future.get() } catch (t: Throwable) { emptyList<Prediction>() }

                val rawText = if (preds.isEmpty()) {
                    "none"
                } else {
                    preds.joinToString(", ") { "${it.label}(${String.format(Locale.US, "%.2f", it.confidence)})" }
                }
                debugParts.add("A${index + 1}: $rawText")

                var angleHasGood = false
                for (p in preds) {
                    val label = p.label.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_')
                    if (p.confidence >= MIN_CONFIDENCE && label in setOf(
                            "hole", "puncture", "hole_or_puncture", "deformed", "deformation", "deformed_carton",
                            "no_straw", "nostraw", "missing_straw", "good"
                        )) {
                        roboCartonDetected = true
                    }
                    if (p.confidence >= ROBO_CONF) {
                        when (label) {
                            "no_straw", "nostraw", "missing_straw" -> roboNoStrawHigh = true
                            "good" -> angleHasGood = true
                        }
                    }
                    if (p.confidence >= ROBO_DEFECT_CONF) {
                        when (label) {
                            "hole", "puncture", "hole_or_puncture" -> roboHoleHigh = true
                            "deformed", "deformation", "deformed_carton" -> roboDeformedHigh = true
                        }
                    }
                }
                if (angleHasGood) roboGoodAngles++

                // Draw valid boxes (>= 0.25): Green = good, Red = any defect.
                val mutable = frames[index].copy(Bitmap.Config.ARGB_8888, true)
                val canvas = Canvas(mutable)
                val boxPaint = Paint().apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 6f
                }
                val textPaint = Paint().apply {
                    textSize = 30f
                    isFakeBoldText = true
                }
                for (p in preds) {
                    if (p.confidence < MIN_CONFIDENCE) continue
                    val isGood = p.label.equals("good", ignoreCase = true)
                    val color = if (isGood) Color.rgb(0, 200, 0) else Color.rgb(230, 30, 30)
                    boxPaint.color = color
                    textPaint.color = color

                    val left = p.x - p.width / 2f
                    val top = p.y - p.height / 2f
                    val right = p.x + p.width / 2f
                    val bottom = p.y + p.height / 2f
                    canvas.drawRect(left, top, right, bottom, boxPaint)
                    canvas.drawText(
                        "${p.label} ${(p.confidence * 100).toInt()}%",
                        left,
                        (top - 8f).coerceAtLeast(30f),
                        textPaint
                    )
                }
                annotatedList.add(mutable)
            }

            // ---- Stage 2: collect the Gemini verdict.
            val gemini = try {
                geminiFuture.get()
            } catch (t: Throwable) {
                geminiFailed.set(true)
                geminiError.set(t.message ?: t.toString())
                null
            }
            val usingRoboflowFallback = gemini == null
            if (usingRoboflowFallback) {
                val msg = geminiError.get().orEmpty().ifBlank { "Gemini did not return a verdict" }
                debugParts.add("Gemini unavailable ($msg); using conservative Roboflow fallback")
            } else {
                gemini?.let { if (it.reason.isNotBlank()) debugParts.add("Gemini: ${it.reason}") }
            }
            val debugLine = debugParts.joinToString(" | ")

            frames.forEach { it.recycle() }

            // If Gemini is unavailable, require a high-confidence good detection at every angle
            // to PASS. Any defect or uncertain/missing Roboflow result conservatively REJECTS.
            val inspection = gemini ?: run {
                val fallbackPass = roboGoodAngles == frames.size && frames.isNotEmpty() &&
                    !roboHoleHigh && !roboDeformedHigh && !roboNoStrawHigh
                GeminiVerdict(
                    cartonPresent = roboCartonDetected,
                    deformed = roboDeformedHigh,
                    hole = roboHoleHigh,
                    noStraw = roboNoStrawHigh,
                    noCarton = !roboCartonDetected,
                    rejected = !fallbackPass,
                    reason = if (fallbackPass) "Roboflow fallback: all captured angles classified good." else
                        "Roboflow fallback: defect detected or result uncertain; inspection rejected."
                )
            }
            val sourceLabel = if (usingRoboflowFallback) "ROBOFLOW FALLBACK" else "GEMINI AI VERIFIED"

            val weight = Phase2Integration.currentWeight()
            val weightDefects = mutableListOf<String>()
            if (weight != null && weight > 0.0) {
                if (weight < 215.0) weightDefects.add("underweight")
                if (weight > 220.0) weightDefects.add("overweight")
            }

            // Union unique Gemini, high-confidence Roboflow, and weight defects.
            val detected = linkedSetOf<String>()
            if (inspection.deformed) detected.add("deformed")
            if (roboDeformedHigh) detected.add("deformed")
            if (inspection.noStraw) detected.add("no_straw")
            if (usingRoboflowFallback && roboNoStrawHigh) detected.add("no_straw")
            if (inspection.hole) detected.add("hole")
            if (roboHoleHigh) detected.add("hole")
            if (!inspection.cartonPresent || inspection.noCarton) detected.add("no_carton")
            detected.addAll(weightDefects)

            // Only classify an empty frame when neither vision model found a carton.
            if (!roboCartonDetected && "no_carton" in detected) {
                val reason = inspection.reason.trim()
                finishOnUi(
                    "REJECT",
                    buildString {
                        append(sourceLabel)
                        if (reason.isNotBlank()) {
                            append('\n').append(if (usingRoboflowFallback) "Roboflow: " else "Gemini: ").append(reason)
                        }
                        append("\nClassification: ").append(detected.joinToString(" + "))
                        append("\nNo Carton Detected in Frame")
                        append("\nNo milk carton was detected by either vision model in the 3 captured angles.")
                        weightDefects.firstOrNull()?.let { append("\nWeight defect: ").append(it) }
                        append("\nPlease check the load-cell trigger, UART noise, and upstream conveyor.")
                    },
                    R.drawable.bg_badge_reject,
                    annotatedList,
                    debugLine
                )
                runOnUiThread {
                    prefs.edit().putInt(KEY_REJECT, prefs.getInt(KEY_REJECT, 0) + 1).apply()
                    updateSessionCounter()
                    beep(90)
                    vibrate(400)
                }
                return@execute
            }

            // Strict mutual exclusion: defects NEVER mix with good.
            val fallbackUncertain = usingRoboflowFallback && detected.isEmpty() &&
                (frames.isEmpty() || roboGoodAngles != frames.size)
            val reason = inspection.reason.trim()
            val noteLine = if (usingRoboflowFallback) "Roboflow: $reason" else "Gemini: $reason"
            if (detected.isEmpty() && !fallbackUncertain && !inspection.rejected) {
                val details = buildString {
                    append(sourceLabel).append('\n')
                    if (reason.isNotBlank()) append(noteLine).append('\n')
                    append("Classification: good")
                }
                finishOnUi("PASS", details, R.drawable.bg_badge_pass, annotatedList, debugLine)
                runOnUiThread {
                    prefs.edit().putInt(KEY_PASS, prefs.getInt(KEY_PASS, 0) + 1).apply()
                    updateSessionCounter()
                    beep(220)
                    vibrate(180)
                }
            } else {
                val details = buildString {
                    append(sourceLabel).append('\n')
                    if (reason.isNotBlank()) append(noteLine).append('\n')
                    append("Classification: ").append(detected.takeIf { it.isNotEmpty() }?.joinToString(" + ") ?: "uncertain")
                }
                finishOnUi("REJECT", details, R.drawable.bg_badge_reject, annotatedList, debugLine)
                runOnUiThread {
                    prefs.edit().putInt(KEY_REJECT, prefs.getInt(KEY_REJECT, 0) + 1).apply()
                    updateSessionCounter()
                    beep(90)
                    vibrate(400)
                }
            }
        }
    }

    private fun finishOnUi(banner: String, details: String, backgroundRes: Int, annotated: List<Bitmap>, debug: String = "") {
        runOnUiThread {
            setTorch(false)
            isRunning = false
            btnStart.isEnabled = true
            tvCountdown.visibility = View.GONE
            reportCard.visibility = View.VISIBLE

            if (annotated.isNotEmpty()) img0.setImageBitmap(annotated[0])
            if (annotated.size > 1) img1.setImageBitmap(annotated[1])
            if (annotated.size > 2) img2.setImageBitmap(annotated[2])

            tvFinalVerdict.text = banner
            tvFinalVerdict.setBackgroundResource(backgroundRes)
            tvStructureResult.text = details
            tvDebug.text = debug
        }
    }

    // ------------------------------------------------------------------ images

    private fun resizeForUpload(src: Bitmap, maxDim: Int = UPLOAD_MAX_DIM): Bitmap {
        // Preserve the exact camera aspect ratio: scale the longest side to maxDim.
        val maxSide = maxOf(src.width, src.height)
        if (maxSide <= maxDim) return src
        val scale = maxDim.toFloat() / maxSide
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun Bitmap.toJpegBytes(quality: Int = JPEG_QUALITY): ByteArray {
        val out = ByteArrayOutputStream()
        compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    override fun onDestroy() {
        setTorch(false)
        super.onDestroy()
        capturedFrames.forEach { it.recycle() }
        capturedFrames.clear()
        try {
            tone?.release()
        } catch (_: Throwable) {
        }
        tone = null
        executor.shutdown()
        pool.shutdown()
    }
}
