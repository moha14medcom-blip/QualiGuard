package com.qualiguard.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Bundle
import android.os.CountDownTimer
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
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
    private lateinit var tvCountdown: TextView
    private lateinit var reportCard: LinearLayout
    private lateinit var tvFinalVerdict: TextView
    private lateinit var tvStructureResult: TextView
    private lateinit var img0: ImageView
    private lateinit var img1: ImageView
    private lateinit var img2: ImageView

    private var imageCapture: ImageCapture? = null
    private lateinit var yoloDetector: YoloDetector
    private val executor = Executors.newSingleThreadExecutor()
    private val capturedFrames = mutableListOf<Bitmap>()
    private var isRunning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        viewFinder = findViewById(R.id.viewFinder)
        etDelay1 = findViewById(R.id.etDelay1)
        etDelay2 = findViewById(R.id.etDelay2)
        etDelay3 = findViewById(R.id.etDelay3)
        btnStart = findViewById(R.id.btnStart)
        tvCountdown = findViewById(R.id.tvCountdown)
        reportCard = findViewById(R.id.reportCard)
        tvFinalVerdict = findViewById(R.id.tvFinalVerdict)
        tvStructureResult = findViewById(R.id.tvStructureResult)
        img0 = findViewById(R.id.img0)
        img1 = findViewById(R.id.img1)
        img2 = findViewById(R.id.img2)

        try {
            yoloDetector = YoloDetector(this)
        } catch (e: Exception) {
            btnStart.isEnabled = false
            tvCountdown.visibility = View.VISIBLE
            tvCountdown.setTextColor(Color.RED)
            tvCountdown.text = "خطأ في الموديل: " + e.message
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 101)
        }

        btnStart.setOnClickListener {
            if (!isRunning) startThreeShotSequence()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && grantResults.isNotEmpty() && grantResults.first() == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(viewFinder.surfaceProvider)
            }
            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .build()

            cameraProvider.unbindAll()
            val camera = cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
            val minZoom = camera.cameraInfo.zoomState.value?.minZoomRatio ?: 1.0f
            camera.cameraControl.setZoomRatio(minZoom)
            camera.cameraControl.enableTorch(true)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startThreeShotSequence() {
        val d1 = (etDelay1.text.toString().toLongOrNull() ?: 4L).coerceAtLeast(1L)
        val d2 = (etDelay2.text.toString().toLongOrNull() ?: 6L).coerceAtLeast(1L)
        val d3 = (etDelay3.text.toString().toLongOrNull() ?: 9L).coerceAtLeast(1L)

        isRunning = true
        btnStart.isEnabled = false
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
            override fun onFinish() { onDone() }
        }.start()
    }

    private fun takePhoto(onCaptured: () -> Unit) {
        val capture = imageCapture ?: run { onCaptured(); return }
        capture.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val bmp = imageProxyToUprightBitmap(image)
                image.close()
                if (bmp != null) capturedFrames.add(bmp)
                onCaptured()
            }
            override fun onError(exception: ImageCaptureException) {
                onCaptured()
            }
        })
    }

    private fun imageProxyToUprightBitmap(image: ImageProxy): Bitmap? {
        val buffer = image.planes.first().buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val rot = image.imageInfo.rotationDegrees.toFloat()
        if (rot == 0f) return raw
        val matrix = Matrix().apply { postRotate(rot) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
    }

    private fun analyzeCleanFullFrames() {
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
                val detections = yoloDetector.detect(frame, confThreshold = 0.45f)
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

                for (det in detections) {
                    val isGood = det.label == "good"
                    paint.color = if (isGood) Color.GREEN else Color.RED
                    textPaint.color = paint.color

                    val scaleX = frame.width / 640f
                    val scaleY = frame.height / 640f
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
            }

            if (goodSeenCount == 0 && noStrawCount >= 2) {
                confirmedDefects.add("no_straw (بدون شفاطة)")
            }

            val isPass = confirmedDefects.isEmpty()

            runOnUiThread {
                isRunning = false
                btnStart.isEnabled = true
                tvCountdown.visibility = View.GONE
                reportCard.visibility = View.VISIBLE

                if (annotatedList.size > 0) img0.setImageBitmap(annotatedList.get(0))
if (annotatedList.size > 1) img1.setImageBitmap(annotatedList.get(1))
if (annotatedList.size > 2) img2.setImageBitmap(annotatedList.get(2))
if (isPass) {
tvFinalVerdict.text = "النتيجة النهائية: سليمة (PASS)"
tvFinalVerdict.setBackgroundColor(Color.parseColor("#1B5E20"))
tvStructureResult.text = "التصنيف: good"
} else {
tvFinalVerdict.text = "النتيجة النهائية: تالفة (REJECT)"
tvFinalVerdict.setBackgroundColor(Color.parseColor("#B71C1C"))
tvStructureResult.text = "التصنيف: ${confirmedDefects.joinToString(" + ")}"
}
}
}
}
}


