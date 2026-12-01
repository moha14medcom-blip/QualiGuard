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
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var viewFinder: PreviewView
    private lateinit var etDelay1: EditText
    private lateinit var etDelay2: EditText
    private lateinit var etDelay3: EditText
    private lateinit var btnStart: Button
    private lateinit var btnTorch: Button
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
    private val capturedFrames = mutableListOf<Bitmap>()
    private var isRunning = false
    private var torchOn = true

    private lateinit var prefs: SharedPreferences
    private var tone: ToneGenerator? = null

    private companion object {
        const val PREFS = "qg_prefs"
        const val KEY_T1 = "t1"
        const val KEY_T2 = "t2"
        const val KEY_T3 = "t3"
        const val KEY_PASS = "passed"
        const val KEY_REJECT = "rejected"
        const val CAMERA_CODE = 101
        const val UPLOAD_SIZE = 640
        const val JPEG_QUALITY = 90
        const val MIN_CONFIDENCE = 0.45f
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
        btnStart = findViewById(R.id.btnStart)
        btnTorch = findViewById(R.id.btnTorch)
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

        btnStart.setOnClickListener { if (!isRunning) startThreeShotSequence() }
        btnTorch.setOnClickListener { toggleTorch() }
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
        etDelay1.setText(prefs.getInt(KEY_T1, 4).toString())
        etDelay2.setText(prefs.getInt(KEY_T2, 6).toString())
        etDelay3.setText(prefs.getInt(KEY_T3, 9).toString())
    }

    private fun saveDelays() {
        prefs.edit()
            .putInt(KEY_T1, etDelay1.text.toString().toIntOrNull() ?: 4)
            .putInt(KEY_T2, etDelay2.text.toString().toIntOrNull() ?: 6)
            .putInt(KEY_T3, etDelay3.text.toString().toIntOrNull() ?: 9)
            .apply()
    }

    private fun updateSessionCounter() {
        val passed = prefs.getInt(KEY_PASS, 0)
        val rejected = prefs.getInt(KEY_REJECT, 0)
        tvSession.text = "Passed: $passed  |  Rejected: $rejected"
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

    private fun toggleTorch() {
        torchOn = !torchOn
        btnTorch.text = if (torchOn) "ON" else "OFF"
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

        val d1 = (etDelay1.text.toString().toLongOrNull() ?: 4L).coerceAtLeast(1L)
        val d2 = (etDelay2.text.toString().toLongOrNull() ?: 6L).coerceAtLeast(1L)
        val d3 = (etDelay3.text.toString().toLongOrNull() ?: 9L).coerceAtLeast(1L)

        isRunning = true
        btnStart.isEnabled = false
        capturedFrames.forEach { it.recycle() }
        capturedFrames.clear()
        reportCard.visibility = View.GONE
        tvCountdown.visibility = View.VISIBLE

        runStepTimer(1, d1) {
            takePhoto {
                runStepTimer(2, d2) {
                    takePhoto {
                        runStepTimer(3, d3) {
                            takePhoto {
                                tvCountdown.text = "Analyzing 3 Angles via Roboflow AI..."
                                analyzeViaRoboflow()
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

    private fun analyzeViaRoboflow() {
        executor.execute {
            if (capturedFrames.isEmpty()) {
                finishOnUi(
                    "CARTON NOT DETECTED",
                    "Unable to detect milk carton in any of the 3 angles. Please reposition and retry.",
                    R.drawable.bg_badge_carton,
                    mutableListOf()
                )
                return@execute
            }

            val annotatedList = mutableListOf<Bitmap>()
            var goodSeen = false
            var holeSeen = false
            var deformedSeen = false
            var noStrawImages = 0
            var totalPredictions = 0
            val debugParts = mutableListOf<String>()

            for ((index, frame) in capturedFrames.withIndex()) {
                val upload = resizeForUpload(frame)
                val raw = try {
                    RoboflowClient.detect(upload.toJpegBytes())
                } catch (t: Throwable) {
                    emptyList()
                }
                // Keep ONLY predictions at or above the acceptance confidence.
                val predictions = raw.filter { it.confidence >= MIN_CONFIDENCE }
                totalPredictions += predictions.size

                // Raw debug line: exact classes & confidences returned by the API.
                val rawText = if (raw.isEmpty()) {
                    "none"
                } else {
                    raw.joinToString(", ") { "${it.label}(${String.format(Locale.US, "%.2f", it.confidence)})" }
                }
                debugParts.add("A${index + 1}: $rawText")

                val mutable = upload.copy(Bitmap.Config.ARGB_8888, true)
                val canvas = Canvas(mutable)
                val boxPaint = Paint().apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 6f
                }
                val textPaint = Paint().apply {
                    textSize = 30f
                    isFakeBoldText = true
                }

                var noStrawThisImage = false
                for (p in predictions) {
                    val label = p.label.lowercase(Locale.US)
                    val isGood = label == "good"
                    val isNoStraw = label == "no_straw"
                    if (isGood) goodSeen = true
                    if (label == "hole") holeSeen = true
                    if (label == "deformed") deformedSeen = true
                    if (isNoStraw) noStrawThisImage = true

                    // Green = good, Red = hard defects (hole/deformed), Amber = no_straw.
                    val color = when {
                        isGood -> Color.rgb(0, 200, 0)
                        isNoStraw -> Color.rgb(255, 179, 0)
                        else -> Color.rgb(230, 30, 30)
                    }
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
                if (noStrawThisImage) noStrawImages++
                annotatedList.add(mutable)

                if (upload !== frame) upload.recycle()
                frame.recycle()
            }
            capturedFrames.clear()

            val debugLine = debugParts.joinToString(" | ")

            if (totalPredictions == 0) {
                finishOnUi(
                    "CARTON NOT DETECTED",
                    "Unable to detect milk carton in any of the 3 angles. Please reposition and retry.",
                    R.drawable.bg_badge_carton,
                    annotatedList,
                    debugLine
                )
                return@execute
            }

            // Any hole/deformed box drawn (>= 0.45) => REJECT, synced with the red boxes.
            val defects = LinkedHashSet<String>()
            if (holeSeen) defects.add("hole")
            if (deformedSeen) defects.add("deformed")
            // no_straw ONLY when no good anywhere AND no_straw seen in >= 2 images.
            if (!goodSeen && noStrawImages >= 2) defects.add("no_straw")

            val isPass = defects.isEmpty()
            if (isPass) {
                finishOnUi("PASS", "Classification: good", R.drawable.bg_badge_pass, annotatedList, debugLine)
                runOnUiThread {
                    prefs.edit().putInt(KEY_PASS, prefs.getInt(KEY_PASS, 0) + 1).apply()
                    updateSessionCounter()
                    beep(220)
                    vibrate(180)
                }
            } else {
                finishOnUi(
                    "REJECT",
                    "Classification: ${defects.joinToString(" + ")}",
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
            }
        }
    }

    private fun finishOnUi(banner: String, details: String, backgroundRes: Int, annotated: List<Bitmap>, debug: String = "") {
        runOnUiThread {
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

    private fun resizeForUpload(src: Bitmap): Bitmap {
        return Bitmap.createScaledBitmap(src, UPLOAD_SIZE, UPLOAD_SIZE, true)
    }

    private fun Bitmap.toJpegBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        return out.toByteArray()
    }

    override fun onDestroy() {
        super.onDestroy()
        capturedFrames.forEach { it.recycle() }
        capturedFrames.clear()
        try {
            tone?.release()
        } catch (_: Throwable) {
        }
        tone = null
        executor.shutdown()
    }
}
