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
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max

/** Final, unified inspection verdict shown in the report card. */
data class InspectionReport(
    val pass: Boolean,
    val classification: String
)

class MainActivity : AppCompatActivity() {

    private companion object {
        const val TAG = "QualiGuard"
        const val CAMERA_PERMISSION_REQUEST = 1001
        const val SHOTS = 3
        const val MAX_FRAME_DIMENSION = 1600

        /** YOLO confidence threshold used for every detection. */
        const val CONF_THRESHOLD = 0.45f

        /** Minimum number of images that must detect `no_straw`. */
        const val NO_STRAW_MIN_IMAGES = 2
    }

    // ---- Views ------------------------------------------------------------
    private lateinit var viewFinder: PreviewView
    private lateinit var etDelay1: EditText
    private lateinit var etDelay2: EditText
    private lateinit var etDelay3: EditText
    private lateinit var btnStart: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvBadge: TextView
    private lateinit var tvClassification: TextView
    private lateinit var ivThumb1: ImageView
    private lateinit var ivThumb2: ImageView
    private lateinit var ivThumb3: ImageView

    // ---- Camera -----------------------------------------------------------
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null

    // ---- Engine / threading ----------------------------------------------
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var countDown: CountDownTimer? = null
    private var yolo: YoloDetector? = null
    private var engineReady = false

    // ---- State ------------------------------------------------------------
    private var running = false
    private val shots = arrayOfNulls<Bitmap>(SHOTS)
    private val displayedThumbs = ArrayList<Bitmap>(SHOTS)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        bindViews()
        btnStart.setOnClickListener { onStartClicked() }

        setStatus("Loading AI model... (جاري تحميل النموذج)")
        loadEngine()

        if (hasCameraPermission()) {
            startCamera()
        } else {
            requestCameraPermission()
        }
    }

    private fun bindViews() {
        viewFinder = findViewById(R.id.viewFinder)
        etDelay1 = findViewById(R.id.etDelay1)
        etDelay2 = findViewById(R.id.etDelay2)
        etDelay3 = findViewById(R.id.etDelay3)
        btnStart = findViewById(R.id.btnStart)
        tvStatus = findViewById(R.id.tvStatus)
        tvBadge = findViewById(R.id.tvBadge)
        tvClassification = findViewById(R.id.tvClassification)
        ivThumb1 = findViewById(R.id.ivThumb1)
        ivThumb2 = findViewById(R.id.ivThumb2)
        ivThumb3 = findViewById(R.id.ivThumb3)
    }

    // ------------------------------------------------------------ permissions

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestCameraPermission() {
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.CAMERA),
            CAMERA_PERMISSION_REQUEST
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION_REQUEST) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startCamera()
            } else {
                toast("Camera permission is required to inspect products")
                setStatus(getString(R.string.status_reject))
            }
        }
    }

    // ----------------------------------------------------------------- camera

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(viewFinder.surfaceProvider)
                }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setTargetRotation(viewFinder.display?.rotation ?: Surface.ROTATION_0)
                    .build()

                provider.unbindAll()
                val bound = provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture
                )
                imageCapture = capture
                camera = bound
                applyWideAngleAndFlash(bound)
            } catch (t: Throwable) {
                Log.e(TAG, "Camera start failed", t)
                toast("Camera failed to start: ${t.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * Pushes the lens to its widest field of view (maximum zoom-out) so the
     * whole carton fits, and keeps the torch on continuously for bright,
     * evenly-lit defect detection.
     */
    private fun applyWideAngleAndFlash(bound: Camera) {
        val control = bound.cameraControl
        try {
            val minZoom = bound.cameraInfo.zoomState.value?.minZoomRatio ?: 1.0f
            control.setZoomRatio(minZoom)
        } catch (t: Throwable) {
            Log.w(TAG, "setZoomRatio failed, falling back to setLinearZoom", t)
            try {
                control.setLinearZoom(0.0f)
            } catch (inner: Throwable) {
                Log.w(TAG, "setLinearZoom failed", inner)
            }
        }
        try {
            control.enableTorch(true)
        } catch (t: Throwable) {
            Log.w(TAG, "enableTorch failed", t)
        }
    }

    // ------------------------------------------------------------------ engine

    private fun loadEngine() {
        analysisExecutor.execute {
            try {
                val detector = YoloDetector(applicationContext)
                yolo = detector
                engineReady = true
                mainHandler.post {
                    if (!running) setStatus(getString(R.string.status_idle))
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Engine load failed", t)
                mainHandler.post {
                    setStatus("AI engine failed to load (فشل تحميل المحرك): ${t.message}")
                }
            }
        }
    }

    // --------------------------------------------------------------- inspection

    private fun onStartClicked() {
        if (running) return
        if (!engineReady) {
            toast("AI model is still loading, please wait...")
            return
        }
        if (!hasCameraPermission()) {
            requestCameraPermission()
            return
        }
        if (imageCapture == null) {
            toast("Camera is not ready yet")
            return
        }

        val delays = intArrayOf(
            readDelay(etDelay1, 4),
            readDelay(etDelay2, 6),
            readDelay(etDelay3, 9)
        )

        running = true
        btnStart.isEnabled = false
        shots.forEachIndexed { i, bmp -> bmp?.recycle(); shots[i] = null }
        resetResultCard()
        runShot(0, delays)
    }

    private fun readDelay(field: EditText, fallback: Int): Int {
        val value = field.text?.toString()?.trim()?.toIntOrNull() ?: fallback
        return value.coerceIn(0, 120)
    }

    private fun runShot(index: Int, delays: IntArray) {
        val seconds = delays[index]
        if (seconds <= 0) {
            captureShot(index, delays)
            return
        }
        countDown?.cancel()
        setStatus("Shot ${index + 1} in ${seconds}s... (التقاط الصورة ${index + 1})")
        countDown = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val remaining = ((millisUntilFinished + 999) / 1000).toInt()
                setStatus("Shot ${index + 1} in ${remaining}s... (التقاط الصورة ${index + 1})")
            }

            override fun onFinish() {
                captureShot(index, delays)
            }
        }.start()
    }

    private fun captureShot(index: Int, delays: IntArray) {
        setStatus("Capturing Shot ${index + 1}... (جاري الالتقاط)")
        captureFrame { bitmap ->
            if (bitmap == null) {
                finishWithFailure("Camera capture failed at Shot ${index + 1} (فشل التقاط الصورة ${index + 1})")
                return@captureFrame
            }
            shots[index] = bitmap
            if (index + 1 < SHOTS) {
                runShot(index + 1, delays)
            } else {
                analyzeAllShots()
            }
        }
    }

    private fun captureFrame(onResult: (Bitmap?) -> Unit) {
        val capture = imageCapture
        if (capture == null) {
            onResult(null)
            return
        }
        try {
            capture.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        var bitmap: Bitmap? = null
                        try {
                            bitmap = imageProxyToBitmap(image)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Frame decode failed", t)
                        } finally {
                            image.close()
                        }
                        onResult(bitmap)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        Log.e(TAG, "takePicture failed", exception)
                        onResult(null)
                    }
                }
            )
        } catch (t: Throwable) {
            Log.e(TAG, "takePicture threw", t)
            onResult(null)
        }
    }

    /**
     * Decodes the JPEG and rotates it by the captured frame's rotation so the
     * carton is always upright (portrait) before it reaches YOLO.
     */
    private fun imageProxyToBitmap(image: ImageProxy): Bitmap? {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)

        var bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null

        val rotation = image.imageInfo.rotationDegrees
        if (rotation != 0) {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated != bitmap) bitmap.recycle()
            bitmap = rotated
        }

        val longest = max(bitmap.width, bitmap.height)
        if (longest > MAX_FRAME_DIMENSION) {
            val scale = MAX_FRAME_DIMENSION.toFloat() / longest
            val scaled = Bitmap.createScaledBitmap(
                bitmap,
                max(1, (bitmap.width * scale).toInt()),
                max(1, (bitmap.height * scale).toInt()),
                true
            )
            if (scaled != bitmap) bitmap.recycle()
            bitmap = scaled
        }
        return bitmap
    }

    // ---------------------------------------------------------------- analysis

    private fun analyzeAllShots() {
        val frames = shots.mapNotNull { it }
        if (frames.size < SHOTS) {
            finishWithFailure("Missing captured frames (لم يتم التقاط الصور الثلاث)")
            return
        }

        setStatus("Running YOLO on 3 angles... (تحليل الصور الثلاث)")
        analysisExecutor.execute { runAnalysis(frames) }
    }

    /**
     * Runs YOLO once on each of the 3 original upright full frames (no TTA),
     * then draws the exact detected boxes onto each captured image. The final
     * report is built from those same boxes so it always matches the images.
     */
    private fun runAnalysis(frames: List<Bitmap>) {
        val detector = yolo
        if (detector == null) {
            mainHandler.post { finishWithFailure("AI engine unavailable (المحرك غير متاح)") }
            return
        }

        try {
            val perImage = ArrayList<List<Detection>>(SHOTS)
            val annotated = ArrayList<Bitmap>(SHOTS)

            for (frame in frames) {
                val result = detector.detect(frame, CONF_THRESHOLD)
                val mapped = result.detections.map {
                    Detection(
                        it.classId,
                        it.label,
                        it.confidence,
                        detector.mapBoxToFrame(it.box, frame.width, frame.height)
                    )
                }
                perImage.add(mapped)
                annotated.add(annotate(frame, mapped))
            }

            val report = buildReport(perImage)
            mainHandler.post { renderReport(report, annotated) }
        } catch (t: Throwable) {
            Log.e(TAG, "Analysis failed", t)
            mainHandler.post { finishWithFailure("Analysis error: ${t.message}") }
        }
    }

    /** Draws the given detections onto a copy of [frame]. Green = good, red = defect. */
    private fun annotate(frame: Bitmap, detections: List<Detection>): Bitmap {
        val out = frame.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val stroke = max(3f, out.width / 180f)
        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = max(22f, out.width / 26f)
            isFakeBoldText = true
        }

        for (d in detections) {
            val color = if (d.label == "good") Color.rgb(0, 190, 0) else Color.rgb(225, 25, 25)
            boxPaint.color = color
            canvas.drawRect(d.box[0], d.box[1], d.box[2], d.box[3], boxPaint)

            val text = "${d.label} ${(d.confidence * 100).toInt()}%"
            val fm = textPaint.fontMetrics
            val textW = textPaint.measureText(text)
            val pad = 6f
            val lineHeight = fm.descent - fm.ascent
            val topY = (d.box[1] - lineHeight - 2 * pad).coerceAtLeast(0f)
            fillPaint.color = color
            canvas.drawRect(
                d.box[0], topY, d.box[0] + textW + 2 * pad, topY + lineHeight + 2 * pad, fillPaint
            )
            canvas.drawText(text, d.box[0] + pad, topY + pad - fm.ascent, textPaint)
        }
        return out
    }

    /**
     * Builds the final report directly from the exact boxes drawn on the 3
     * thumbnails, so the report always matches the images 100%:
     *  - any image with a `hole`     -> include `hole`
     *  - any image with a `deformed` -> include `deformed`
     *  - no image with a `good` AND >= 2 images with `no_straw`
     *    -> include `no_straw`
     *  - otherwise                   -> `good` (PASS)
     * Multiple defects are combined with " + ".
     */
    private fun buildReport(perImage: List<List<Detection>>): InspectionReport {
        val labels = LinkedHashSet<String>()

        if (perImage.any { image -> image.any { it.label == "hole" } }) labels.add("hole")
        if (perImage.any { image -> image.any { it.label == "deformed" } }) labels.add("deformed")

        val goodSeen = perImage.any { image -> image.any { it.label == "good" } }
        val noStrawImages = perImage.count { image -> image.any { it.label == "no_straw" } }
        if (!goodSeen && noStrawImages >= NO_STRAW_MIN_IMAGES) labels.add("no_straw")

        if (labels.isEmpty()) labels.add("good")

        val classification = labels.joinToString(" + ")
        return InspectionReport(pass = classification == "good", classification = classification)
    }

    // ----------------------------------------------------------------- render

    private fun renderReport(report: InspectionReport, thumbnails: List<Bitmap>) {
        running = false
        btnStart.isEnabled = true

        showThumbnails(thumbnails)

        if (report.pass) {
            tvBadge.setBackgroundResource(R.drawable.bg_badge_pass)
            tvBadge.text = getString(R.string.verdict_pass)
        } else {
            tvBadge.setBackgroundResource(R.drawable.bg_badge_reject)
            tvBadge.text = getString(R.string.verdict_reject)
        }

        tvClassification.text = report.classification

        setStatus(
            if (report.pass) getString(R.string.status_pass)
            else getString(R.string.status_reject)
        )
    }

    private fun showThumbnails(thumbs: List<Bitmap>) {
        clearThumbnails()
        displayedThumbs.addAll(thumbs)
        val views = arrayOf(ivThumb1, ivThumb2, ivThumb3)
        for (i in views.indices) {
            val bmp = thumbs.getOrNull(i)
            views[i].setImageBitmap(bmp)
            views[i].visibility = if (bmp != null) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun clearThumbnails() {
        displayedThumbs.forEach { it.recycle() }
        displayedThumbs.clear()
        ivThumb1.setImageDrawable(null)
        ivThumb2.setImageDrawable(null)
        ivThumb3.setImageDrawable(null)
    }

    private fun resetResultCard() {
        clearThumbnails()
        tvBadge.setBackgroundResource(R.drawable.bg_badge_neutral)
        tvBadge.text = getString(R.string.badge_ready)
        tvClassification.text = getString(R.string.placeholder)
    }

    private fun finishWithFailure(reason: String) {
        running = false
        btnStart.isEnabled = true
        clearThumbnails()
        tvBadge.setBackgroundResource(R.drawable.bg_badge_reject)
        tvBadge.text = getString(R.string.verdict_reject)
        tvClassification.text = reason
        setStatus(getString(R.string.status_reject))
    }

    private fun setStatus(message: String) {
        tvStatus.text = message
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // --------------------------------------------------------------- lifecycle

    override fun onDestroy() {
        countDown?.cancel()
        countDown = null
        mainHandler.removeCallbacksAndMessages(null)
        clearThumbnails()
        shots.forEachIndexed { i, bmp ->
            bmp?.recycle()
            shots[i] = null
        }
        yolo?.close()
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}
