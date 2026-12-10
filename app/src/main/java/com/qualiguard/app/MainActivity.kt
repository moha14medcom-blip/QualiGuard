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
    private lateinit var etApiKey: EditText
    private lateinit var btnStart: Button
    private lateinit var tvCountdown: TextView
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
    private var torchOn = false
    private lateinit var prefs: SharedPreferences

    private companion object {
        const val PREFS = "qg_prefs"
        const val KEY_T1 = "t1"
        const val KEY_T2 = "t2"
        const val KEY_T3 = "t3"
        const val KEY_GEMINI = "gemini_key"
        const val KEY_PASS = "passed"
        const val KEY_REJECT = "rejected"
        const val CAMERA_CODE = 101
        const val PRESET_GEMINI_API_KEY = "AQ.Ab8RN6KLD8qFSz1aZtWdEqxuCPrIM5ZQF2mf5ZAnVo59CYPZCw"
        const val UPLOAD_MAX_DIM = 1280
        const val GEMINI_MAX_DIM = 768
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getString(KEY_GEMINI, null).isNullOrBlank()) {
            prefs.edit().putString(KEY_GEMINI, PRESET_GEMINI_API_KEY).apply()
        }
        viewFinder = findViewById(R.id.viewFinder)
        etDelay1 = findViewById(R.id.etDelay1); etDelay2 = findViewById(R.id.etDelay2); etDelay3 = findViewById(R.id.etDelay3)
        etApiKey = findViewById(R.id.etGeminiKey)
        btnStart = findViewById(R.id.btnStart); tvCountdown = findViewById(R.id.tvCountdown)
        reportCard = findViewById(R.id.reportCard); tvFinalVerdict = findViewById(R.id.tvFinalVerdict)
        tvStructureResult = findViewById(R.id.tvStructureResult); img0 = findViewById(R.id.img0); img1 = findViewById(R.id.img1); img2 = findViewById(R.id.img2); tvDebug = findViewById(R.id.tvDebug)
        restoreDelays()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), CAMERA_CODE)
        btnStart.setOnClickListener { if (!isRunning) startThreeShotSequence() }
    }

    private fun restoreDelays() {
        etDelay1.setText(prefs.getInt(KEY_T1, 4).toString()); etDelay2.setText(prefs.getInt(KEY_T2, 6).toString()); etDelay3.setText(prefs.getInt(KEY_T3, 9).toString())
        etApiKey.setText(prefs.getString(KEY_GEMINI, PRESET_GEMINI_API_KEY).orEmpty())
    }

    private fun saveDelays() {
        prefs.edit().putInt(KEY_T1, etDelay1.text.toString().toIntOrNull() ?: 4)
            .putInt(KEY_T2, etDelay2.text.toString().toIntOrNull() ?: 6).putInt(KEY_T3, etDelay3.text.toString().toIntOrNull() ?: 9)
            .putString(KEY_GEMINI, prefs.getString(KEY_GEMINI, PRESET_GEMINI_API_KEY) ?: PRESET_GEMINI_API_KEY).apply()
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(viewFinder.surfaceProvider) }
                imageCapture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
                camera?.cameraControl?.enableTorch(torchOn)
            } catch (e: Exception) { Toast.makeText(this, "Camera unavailable: ${e.message}", Toast.LENGTH_LONG).show() }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == CAMERA_CODE && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
    }

    private fun setTorch(enabled: Boolean) {
        torchOn = enabled
        camera?.cameraControl?.enableTorch(enabled)
    }

    private fun startThreeShotSequence() {
        saveDelays()
        val delays = listOf(etDelay1, etDelay2, etDelay3).map { (it.text.toString().toLongOrNull() ?: 3L).coerceIn(1L, 120L) }
        isRunning = true; btnStart.isEnabled = false; capturedFrames.forEach(Bitmap::recycle); capturedFrames.clear()
        reportCard.visibility = View.GONE; tvCountdown.visibility = View.VISIBLE; setTorch(true)
        fun step(index: Int) {
            if (index >= delays.size) { analyzeHybrid(); return }
            object : CountDownTimer(delays[index] * 1000, 250) {
                override fun onTick(left: Long) { tvCountdown.text = "Angle ${index + 1}/3 · ${(left / 1000) + 1}s" }
                override fun onFinish() { takePhoto { step(index + 1) } }
            }.start()
        }
        step(0)
    }

    private fun takePhoto(done: () -> Unit) {
        val capture = imageCapture ?: run { done(); return }
        capture.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                imageProxyToBitmap(image)?.let(capturedFrames::add); image.close(); done()
            }
            override fun onError(exception: ImageCaptureException) { done() }
        })
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap? {
        return try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val rotation = image.imageInfo.rotationDegrees
            if (rotation == 0) {
                source
            } else {
                Bitmap.createBitmap(
                    source,
                    0,
                    0,
                    source.width,
                    source.height,
                    Matrix().apply { postRotate(rotation.toFloat()) },
                    true
                ).also { if (it !== source) source.recycle() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun analyzeHybrid() {
        tvCountdown.text = "Inspecting…"
        executor.execute {
            val frames = capturedFrames.toList(); capturedFrames.clear()
            if (frames.isEmpty()) { finish("REJECT", "No camera images captured."); return@execute }
            val robo = frames.map { bitmap ->
                try {
                    val scaled = resizeForUpload(bitmap, UPLOAD_MAX_DIM)
                    val out = ByteArrayOutputStream(); scaled.compress(Bitmap.CompressFormat.JPEG, 90, out)
                    if (scaled !== bitmap) scaled.recycle()
                    RoboflowClient.detect(out.toByteArray())
                } catch (_: Throwable) { emptyList<Prediction>() }
            }
            val hole = robo.flatten().any { it.label.equals("hole", true) && it.confidence >= .65f }
            val deformed = robo.flatten().any { it.label.equals("deformed", true) && it.confidence >= .65f }
            val apiKey = prefs.getString(KEY_GEMINI, PRESET_GEMINI_API_KEY).orEmpty().trim()
            val gemini = try {
                if (apiKey.isBlank() || apiKey == "REPLACE_WITH_KEY") null else GeminiClient.inspect(frames.map { bitmap ->
                    val scaled = resizeForUpload(bitmap, GEMINI_MAX_DIM); val out = ByteArrayOutputStream(); scaled.compress(Bitmap.CompressFormat.JPEG, 80, out); if (scaled !== bitmap) scaled.recycle(); out.toByteArray()
                }, apiKey)
            } catch (_: Throwable) { null }
            frames.forEach { it.recycle() }
            val rejected = hole || deformed || (gemini?.let { it.deformed || it.hole || it.noStraw || !it.cartonPresent } ?: false)
            val verdict = if (rejected) "REJECT" else "PASS"
            val details = if (gemini == null) "Roboflow fallback verdict (Gemini temporarily unavailable)." else gemini.reason
            finish(verdict, details)
            runOnUiThread {
                val key = if (verdict == "PASS") KEY_PASS else KEY_REJECT
                prefs.edit().putInt(key, prefs.getInt(key, 0) + 1).apply()
            }
        }
    }

    private fun finish(verdict: String, details: String) = runOnUiThread {
        setTorch(false); isRunning = false; btnStart.isEnabled = true; tvCountdown.visibility = View.GONE
        reportCard.visibility = View.VISIBLE; tvFinalVerdict.text = verdict
        tvFinalVerdict.setBackgroundResource(if (verdict == "PASS") R.drawable.bg_badge_pass else R.drawable.bg_badge_reject)
        tvStructureResult.text = details
    }

    private fun resizeForUpload(src: Bitmap, maxDim: Int): Bitmap {
        val largest = maxOf(src.width, src.height); if (largest <= maxDim) return src
        val ratio = maxDim.toFloat() / largest
        return Bitmap.createScaledBitmap(src, (src.width * ratio).toInt().coerceAtLeast(1), (src.height * ratio).toInt().coerceAtLeast(1), true)
    }

    override fun onPause() { super.onPause(); saveDelays() }
    override fun onDestroy() {
        setTorch(false); capturedFrames.forEach { it.recycle() }; capturedFrames.clear(); executor.shutdown()
        super.onDestroy()
    }
}
