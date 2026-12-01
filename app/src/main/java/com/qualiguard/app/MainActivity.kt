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

    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null

    // Nullable + defensively initialised so a model problem never crashes startup.
    private var yoloDetector: YoloDetector? = null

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

        restoreDelays()
        updateSessionCounter()

        try {
            tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
        } catch (_: Throwable) {
            tone = null
        }

        // Hardened model init: any failure is shown on screen instead of crashing.
        try {
            yoloDetector = YoloDetector(applicationContext)
        } catch (t: Throwable) {
            yoloDetector = null
            btnStart.isEnabled = false
            tvCountdown.visibility = View.VISIBLE
            tvCountdown.setTextColor(Color.RED)
            tvCountdown.text = "خطأ في الموديل: ${t.message}"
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
        tvSession.text = "سليمة: $passed  |  تالفة: $rejected"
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

                    // Widest field of view; unsupported flags must never crash.
                    try {
                        val minZoom = bound.cameraInfo.zoomState.value?.minZoomRatio ?: 1.0f
                        bound.cameraControl.setZoomRatio(minZoom)
                    } catch (_: Throwable) {
                    }
                    applyTorch()
                } catch (t: Throwable) {
                    Toast.makeText(this, "تعذر تشغيل الكاميرا: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (t: Throwable) {
            Toast.makeText(this, "تعذر تشغيل الكاميرا: ${t.message}", Toast.LENGTH_LONG).show()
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
        if (yoloDetector == null) {
            Toast.makeText(this, "الموديل غير جاهز", Toast.LENGTH_SHORT).show()
            return
        }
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
                                tvCountdown.text = "جاري تحليل الزوايا الثلاث..."
                                analyzeCleanFullFrames()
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
                tvCountdown.text = "التقاط الزاوية ($shotNum / 3) خلال $secLeft ثانية..."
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

    private fun analyzeCleanFullFrames() {
        val detector = yoloDetector
        if (detector == null) {
            runOnUiThread {
                isRunning = false
                btnStart.isEnabled = true
                tvCountdown.visibility = View.GONE
                Toast.makeText(this, "الموديل غير جاهز", Toast.LENGTH_SHORT).show()
            }
            return
        }

        executor.execute {
            if (capturedFrames.isEmpty()) {
                runOnUiThread {
                    isRunning = false
                    btnStart.isEnabled = true
                    tvCountdown.visibility = View.GONE
                    Toast.makeText(this, "تعذر التقاط الصور", Toast.LENGTH_SHORT).show()
                }
                return@execute
            }

            val annotatedList = mutableListOf<Bitmap>()
            val confirmedDefects = mutableSetOf<String>()
            var goodSeenCount = 0
            var noStrawCount = 0

            for (frame in capturedFrames) {
                val detections = try {
                    detector.detect(frame, confThreshold = 0.45f)
                } catch (t: Throwable) {
                    emptyList()
                }

                val mutableBmp = frame.copy(Bitmap.Config.ARGB_8888, true)
                val canvas = Canvas(mutableBmp)
                val paint = Paint().apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 8f
                }
                val textPaint = Paint().apply {
                    textSize = 36f
                    isFakeBoldText = true
                }

                val scaleX = frame.width / 640f
                val scaleY = frame.height / 640f

                for (det in detections) {
                    val isGood = det.label == "good"
                    paint.color = if (isGood) Color.rgb(0, 200, 0) else Color.rgb(230, 30, 30)
                    textPaint.color = paint.color

                    val l = det.box.left * scaleX
                    val t = det.box.top * scaleY
                    val r = det.box.right * scaleX
                    val b = det.box.bottom * scaleY
                    canvas.drawRect(l, t, r, b, paint)
                    canvas.drawText("${det.label} ${(det.confidence * 100).toInt()}%", l, maxOf(40f, t - 10f), textPaint)

                    if (det.label == "hole") confirmedDefects.add("hole (ثقب)")
                    if (det.label == "deformed") confirmedDefects.add("deformed (تشوه)")
                    if (det.label == "good") goodSeenCount++
                    if (det.label == "no_straw") noStrawCount++
                }
                annotatedList.add(mutableBmp)
                frame.recycle()
            }
            capturedFrames.clear()

            if (goodSeenCount == 0 && noStrawCount >= 2) {
                confirmedDefects.add("no_straw (بدون شفاطة)")
            }

            val isPass = confirmedDefects.isEmpty()

            runOnUiThread {
                isRunning = false
                btnStart.isEnabled = true
                tvCountdown.visibility = View.GONE
                reportCard.visibility = View.VISIBLE

                if (annotatedList.isNotEmpty()) img0.setImageBitmap(annotatedList[0])
                if (annotatedList.size > 1) img1.setImageBitmap(annotatedList[1])
                if (annotatedList.size > 2) img2.setImageBitmap(annotatedList[2])

                if (isPass) {
                    tvFinalVerdict.text = "سليمة (PASS)"
                    tvFinalVerdict.setBackgroundResource(R.drawable.bg_badge_pass)
                    tvStructureResult.text = "التصنيف: good"
                    prefs.edit().putInt(KEY_PASS, prefs.getInt(KEY_PASS, 0) + 1).apply()
                    beep(220)
                    vibrate(180)
                } else {
                    tvFinalVerdict.text = "تالفة (REJECT)"
                    tvFinalVerdict.setBackgroundResource(R.drawable.bg_badge_reject)
                    tvStructureResult.text = "التصنيف: ${confirmedDefects.joinToString(" + ")}"
                    prefs.edit().putInt(KEY_REJECT, prefs.getInt(KEY_REJECT, 0) + 1).apply()
                    beep(90)
                    vibrate(400)
                }
                updateSessionCounter()
            }
        }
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
