package com.qualiguard.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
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
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max

/** Per-angle result shown in the breakdown list. */
data class AngleReport(
    val index: Int,
    val topLabel: String?,
    val confidence: Float,
    val date: LocalDate?,
    val rawText: String
)

/** Final combined verdict. */
data class InspectionReport(
    val pass: Boolean,
    val reasons: List<String>,
    val angles: List<AngleReport>,
    val dateNote: String
)

class MainActivity : AppCompatActivity() {

    private companion object {
        const val TAG = "QualiGuard"
        const val CAMERA_PERMISSION_REQUEST = 1001
        const val SHOTS = 3
        const val MAX_FRAME_DIMENSION = 1600
        val DISPLAY_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
    }

    // ---- Views ------------------------------------------------------------
    private lateinit var viewFinder: PreviewView
    private lateinit var etDelay1: EditText
    private lateinit var etDelay2: EditText
    private lateinit var etDelay3: EditText
    private lateinit var btnStart: Button
    private lateinit var tvStatus: TextView
    private lateinit var cardResult: LinearLayout
    private lateinit var tvResultTitle: TextView
    private lateinit var tvResultReasons: TextView
    private lateinit var tvBreakdown: TextView

    // ---- Camera -----------------------------------------------------------
    private var imageCapture: ImageCapture? = null

    // ---- Engine / threading ----------------------------------------------
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var countDown: CountDownTimer? = null
    private var yolo: YoloDetector? = null
    private var dateVerifier: DateVerifier? = null
    private var enginesReady = false

    // ---- State ------------------------------------------------------------
    private var running = false
    private val shots = arrayOfNulls<Bitmap>(SHOTS)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        bindViews()
        btnStart.setOnClickListener { onStartClicked() }

        setStatus("Loading AI model... (جاري تحميل النموذج)")
        loadEngines()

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
        cardResult = findViewById(R.id.cardResult)
        tvResultTitle = findViewById(R.id.tvResultTitle)
        tvResultReasons = findViewById(R.id.tvResultReasons)
        tvBreakdown = findViewById(R.id.tvBreakdown)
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
                setStatus("REJECT — camera permission denied (تم رفض إذن الكاميرا)")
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
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture
                )
                imageCapture = capture
            } catch (t: Throwable) {
                Log.e(TAG, "Camera start failed", t)
                toast("Camera failed to start: ${t.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ------------------------------------------------------------------ engines

    private fun loadEngines() {
        analysisExecutor.execute {
            try {
                val detector = YoloDetector(applicationContext)
                val verifier = DateVerifier()
                yolo = detector
                dateVerifier = verifier
                enginesReady = true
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
        if (!enginesReady) {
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

        setStatus("Analyzing 3 angles... (تحليل الزوايا الثلاث)")

        analysisExecutor.execute { runAnalysis(frames) }
    }

    private fun runAnalysis(frames: List<Bitmap>) {
        val detector = yolo
        val verifier = dateVerifier
        if (detector == null || verifier == null) {
            mainHandler.post { finishWithFailure("AI engine unavailable (المحرك غير متاح)") }
            return
        }

        try {
            val yoloResults = ArrayList<YoloResult>(SHOTS)
            val angles = ArrayList<AngleReport>(SHOTS)
            val allDates = ArrayList<LocalDate>()

            for (i in 0 until SHOTS) {
                val frame = frames[i]
                val result = detector.detect(frame)
                yoloResults.add(result)

                val text = verifier.recognize(frame)
                val dates = verifier.findDates(text)
                allDates.addAll(dates)

                angles.add(
                    AngleReport(
                        index = i + 1,
                        topLabel = result.top?.label,
                        confidence = result.top?.confidence ?: 0f,
                        date = latest(dates),
                        rawText = text
                    )
                )
            }

            val report = buildReport(yoloResults, angles, allDates)
            mainHandler.post { renderReport(report) }
        } catch (t: Throwable) {
            Log.e(TAG, "Analysis failed", t)
            mainHandler.post { finishWithFailure("Analysis error: ${t.message}") }
        }
    }

    private fun buildReport(
        yoloResults: List<YoloResult>,
        angles: List<AngleReport>,
        allDates: List<LocalDate>
    ): InspectionReport {
        val reasons = ArrayList<String>()

        // ---- 3-angle structural voting ------------------------------------
        val hasHole = yoloResults.any { it.has("hole") }
        val hasDeformed = yoloResults.any { it.has("deformed") }
        val noStrawEveryShot = yoloResults.all { it.has("no_straw") }
        val goodSeenAnyShot = yoloResults.any { it.has("good") }

        if (hasHole) reasons.add("Structure REJECT — Defect: hole (عيب: ثقب)")
        if (hasDeformed) reasons.add("Structure REJECT — Defect: deformed (عيب: تشوه)")
        if (reasons.isEmpty() && (noStrawEveryShot || !goodSeenAnyShot)) {
            reasons.add("Structure REJECT — Defect: no_straw (عيب: بدون شفاطة)")
        }

        // ---- expiry date validation ---------------------------------------
        val dateNote: String
        if (allDates.isEmpty()) {
            dateNote = "Date REJECT — Unreadable / Missing Date (تاريخ غير مقروء أو مفقود)"
            reasons.add(dateNote)
        } else {
            val expiry = latest(allDates)!!
            val today = LocalDate.now()
            dateNote = if (expiry.isBefore(today)) {
                "Date REJECT — Expired Date: ${expiry.format(DISPLAY_DATE)} (تاريخ منتهي الصلاحية)"
            } else {
                "Date PASS — Valid Date: ${expiry.format(DISPLAY_DATE)} (تاريخ صالح)"
            }
            if (expiry.isBefore(today)) reasons.add(dateNote)
        }

        return InspectionReport(
            pass = reasons.isEmpty(),
            reasons = reasons,
            angles = angles,
            dateNote = dateNote
        )
    }

    private fun latest(dates: List<LocalDate>): LocalDate? {
        var best: LocalDate? = null
        for (date in dates) {
            val current = best
            if (current == null || date.isAfter(current)) best = date
        }
        return best
    }

    // ----------------------------------------------------------------- render

    private fun renderReport(report: InspectionReport) {
        running = false
        btnStart.isEnabled = true

        cardResult.setBackgroundResource(
            if (report.pass) R.drawable.bg_result_pass else R.drawable.bg_result_reject
        )
        tvResultTitle.text = if (report.pass) "PASS (سليمة)" else "REJECT (تالفة)"

        val summary = StringBuilder()
        if (report.pass) {
            summary.append("No structural defects detected (لا توجد عيوب في البنية)\n")
            summary.append(report.dateNote)
        } else {
            report.reasons.forEachIndexed { i, reason ->
                summary.append("• ").append(reason)
                if (i != report.reasons.lastIndex) summary.append('\n')
            }
        }
        tvResultReasons.text = summary.toString()

        setStatus(
            if (report.pass) "PASS (سليمة) — product accepted (المنتج مطابق)"
            else "REJECT (تالفة) — see the reasons below (راجع الأسباب أدناه)"
        )

        val breakdown = StringBuilder()
        for (angle in report.angles) {
            val label = angle.topLabel ?: "none"
            val confidence = if (angle.topLabel != null) {
                String.format("%.1f%%", angle.confidence * 100f)
            } else {
                "0.0%"
            }
            breakdown.append("Shot #").append(angle.index).append(": ").append(label)
                .append(" ").append(confidence)
                .append("  |  Expiry: ")
                .append(angle.date?.format(DISPLAY_DATE) ?: "—")
                .append('\n')

            val raw = angle.rawText.replace('\n', ' ').trim()
            breakdown.append("   OCR: ")
                .append(if (raw.isEmpty()) "(no text)" else raw.take(90))
                .append('\n')
        }
        tvBreakdown.text = breakdown.toString().trimEnd()
    }

    private fun resetResultCard() {
        cardResult.setBackgroundResource(R.drawable.bg_result_neutral)
        tvResultTitle.text = "INSPECTION RESULT (نتيجة الفحص)"
        tvResultReasons.text = "—"
        tvBreakdown.text = "Shot #1: —\nShot #2: —\nShot #3: —"
    }

    private fun finishWithFailure(reason: String) {
        running = false
        btnStart.isEnabled = true
        cardResult.setBackgroundResource(R.drawable.bg_result_reject)
        tvResultTitle.text = "REJECT (تالفة)"
        tvResultReasons.text = "• $reason"
        setStatus("REJECT (تالفة) — $reason")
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
        shots.forEachIndexed { i, bmp ->
            bmp?.recycle()
            shots[i] = null
        }
        yolo?.close()
        dateVerifier?.close()
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}
