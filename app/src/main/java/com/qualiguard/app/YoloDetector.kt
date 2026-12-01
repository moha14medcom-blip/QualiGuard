package com.qualiguard.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A single YOLO detection in the 640x640 letterboxed input space.
 */
data class Detection(
    val classId: Int,
    val label: String,
    val confidence: Float,
    val box: FloatArray
) {
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

/**
 * Result of running the detector on one frame.
 */
data class YoloResult(val detections: List<Detection>) {
    val top: Detection? get() = detections.firstOrNull()

    /** True when a detection of [label] with at least [minConfidence] exists. */
    fun has(label: String, minConfidence: Float = 0f): Boolean =
        detections.any { it.label == label && it.confidence >= minConfidence }
}

/**
 * LiteRT (TFLite) inference engine.
 *
 * Loads the full-precision FP32 model `best.tflite` for maximum accuracy and
 * falls back to `best_w8a32.tflite` only when the FP32 model is missing.
 *
 * The tensor layout is inspected at runtime, so the code is immune to shape
 * mismatches:
 *  - input  : [1, 3, 640, 640] (NCHW, planar RGB float32 normalized 0..1 as
 *             exported by Ultralytics `format=litert`) or [1, H, W, 3] (NHWC)
 *  - output : [1, 8, 8400] (raw YOLOv8 head: rows 0..3 = cx, cy, w, h and
 *             rows 4..7 = class scores), NMS applied here
 *             or [1, N, 6] (end-to-end export that already contains NMS)
 *
 * Preprocessing uses Letterbox padding (aspect ratio preserved, gray 114 pad).
 * Boxes that arrive normalized (0..1) are scaled to input pixels before NMS.
 */
class YoloDetector(context: Context) {

    companion object {
        private const val TAG = "QualiGuard/Yolo"

        /** Full-precision FP32 model (preferred for maximum accuracy). */
        const val MODEL_FILE_FP32 = "best.tflite"

        /** Quantized fallback used only when the FP32 model is absent. */
        const val MODEL_FILE_FALLBACK = "best_w8a32.tflite"

        const val CONF_THRESHOLD = 0.45f
        const val IOU_THRESHOLD = 0.45f
        const val MAX_DETECTIONS = 100

        private const val PAD_VALUE = 114

        /** Exact class order of the exported model. */
        val LABELS = arrayOf("deformed", "good", "hole", "no_straw")
    }

    private val interpreter: Interpreter
    private val inputShape: IntArray
    private val outputShape: IntArray
    private val outputElements: Int

    private val inW: Int
    private val inH: Int
    private val channelsFirst: Boolean
    private val floatInput: Boolean
    private val floatOutput: Boolean
    private val uint8Output: Boolean

    private val outScale: Float
    private val outZeroPoint: Int

    private val inputBuffer: ByteBuffer
    private val outputBuffer: ByteBuffer

    private val paddedBitmap: Bitmap
    private val paddedCanvas: Canvas
    private val paddedPaint: Paint
    private val pixels: IntArray

    init {
        val model = openModel(context)
        interpreter = buildInterpreter(model)

        inputShape = interpreter.getInputTensor(0).shape()
        outputShape = interpreter.getOutputTensor(0).shape()
        outputElements = outputShape.fold(1) { acc, v -> acc * max(v, 1) }

        // ---- dynamic input layout -------------------------------------------
        if (inputShape.size == 4 && inputShape[1] == 3) {
            channelsFirst = true
            inH = inputShape[2]
            inW = inputShape[3]
        } else if (inputShape.size == 4) {
            channelsFirst = false
            inH = inputShape[1]
            inW = inputShape[2]
        } else {
            throw IllegalStateException("Unsupported input shape ${inputShape.joinToString()}")
        }

        val inType = interpreter.getInputTensor(0).dataType()
        floatInput = inType == DataType.FLOAT32
        if (inType != DataType.FLOAT32 && inType != DataType.UINT8 && inType != DataType.INT8) {
            throw IllegalStateException("Unsupported input type $inType")
        }

        val outType = interpreter.getOutputTensor(0).dataType()
        floatOutput = outType == DataType.FLOAT32
        uint8Output = outType == DataType.UINT8
        val params = interpreter.getOutputTensor(0).quantizationParams()
        outScale = if (params != null && params.scale > 0f) params.scale else 1f
        outZeroPoint = params?.zeroPoint ?: 0

        val bytesPerInput = if (floatInput) 4 else 1
        inputBuffer = ByteBuffer
            .allocateDirect(inW * inH * 3 * bytesPerInput)
            .order(ByteOrder.nativeOrder())

        val bytesPerOutput = if (floatOutput) 4 else 1
        outputBuffer = ByteBuffer
            .allocateDirect(outputElements * bytesPerOutput)
            .order(ByteOrder.nativeOrder())

        paddedBitmap = Bitmap.createBitmap(inW, inH, Bitmap.Config.ARGB_8888)
        paddedCanvas = Canvas(paddedBitmap)
        paddedPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        pixels = IntArray(inW * inH)

        Log.i(
            TAG,
            "model ready input=${inputShape.joinToString()} output=${outputShape.joinToString()} " +
                "inType=$inType outType=$outType scale=$outScale zp=$outZeroPoint"
        )
    }

    /** Runs detection on one frame. Thread-safe (single reusable scratch buffers). */
    @Synchronized
    fun detect(bitmap: Bitmap, confThreshold: Float = CONF_THRESHOLD): YoloResult {
        preprocess(bitmap)
        inputBuffer.rewind()
        outputBuffer.rewind()
        interpreter.run(inputBuffer, outputBuffer)
        return YoloResult(postprocess(confThreshold))
    }

    // ------------------------------------------------------------------ input

    private fun preprocess(bitmap: Bitmap) {
        val scale = min(inW / bitmap.width.toFloat(), inH / bitmap.height.toFloat())
        val newW = max(1, (bitmap.width * scale).roundToInt())
        val newH = max(1, (bitmap.height * scale).roundToInt())
        val dx = (inW - newW) / 2f
        val dy = (inH - newH) / 2f

        paddedCanvas.drawColor(Color.rgb(PAD_VALUE, PAD_VALUE, PAD_VALUE))
        paddedCanvas.drawBitmap(
            bitmap,
            null,
            RectF(dx, dy, dx + newW, dy + newH),
            paddedPaint
        )
        paddedBitmap.getPixels(pixels, 0, inW, 0, 0, inW, inH)

        inputBuffer.rewind()
        if (floatInput) {
            val fb = inputBuffer.asFloatBuffer()
            fb.rewind()
            if (channelsFirst) {
                // NCHW: one contiguous plane per channel
                val plane = inW * inH
                for (c in 0 until 3) {
                    val base = c * plane
                    for (p in 0 until plane) {
                        fb.put(base + p, channelValue(pixels[p], c) / 255f)
                    }
                }
            } else {
                var p = 0
                for (y in 0 until inH) {
                    for (x in 0 until inW) {
                        val px = pixels[p]
                        fb.put(channelValue(px, 0) / 255f)
                        fb.put(channelValue(px, 1) / 255f)
                        fb.put(channelValue(px, 2) / 255f)
                        p++
                    }
                }
            }
            inputBuffer.position(0)
        } else {
            val isSigned = interpreter.getInputTensor(0).dataType() == DataType.INT8
            if (channelsFirst) {
                val ch = ByteArray(inW * inH)
                for (c in 0 until 3) {
                    var p = 0
                    for (i in 0 until inW * inH) {
                        val v = channelValue(pixels[i], c)
                        ch[p] = if (isSigned) (v - 128).toByte() else v.toByte()
                        p++
                    }
                    inputBuffer.put(ch)
                }
            } else {
                for (i in 0 until inW * inH) {
                    val px = pixels[i]
                    for (c in 0 until 3) {
                        val v = channelValue(px, c)
                        inputBuffer.put(if (isSigned) (v - 128).toByte() else v.toByte())
                    }
                }
            }
            inputBuffer.position(0)
        }
    }

    private fun channelValue(pixel: Int, channel: Int): Int = when (channel) {
        0 -> (pixel shr 16) and 0xFF // R
        1 -> (pixel shr 8) and 0xFF  // G
        else -> pixel and 0xFF       // B
    }

    // ----------------------------------------------------------------- output

    /** Reads element [index] of the (flattened, row-major) output tensor. */
    private fun raw(index: Int): Float {
        if (floatOutput) return outputBuffer.getFloat(index * 4)
        val stored = outputBuffer.get(index).toInt()
        // UINT8 is unsigned, INT8 already comes back signed
        val value = if (uint8Output) stored and 0xFF else stored
        return (value - outZeroPoint) * outScale
    }

    private fun postprocess(confThreshold: Float): List<Detection> {
        // Drop leading batch dims of size 1 -> [attrs, anchors] or [rows, 6]
        var dims = outputShape.toMutableList()
        while (dims.size > 2 && dims.first() == 1) dims = dims.drop(1).toMutableList()

        if (dims.size < 2) {
            Log.w(TAG, "Unsupported output shape ${outputShape.joinToString()}")
            return emptyList()
        }

        val a = dims[0]
        val b = dims[1]

        // End-to-end export: [N, 6] -> x1, y1, x2, y2, score, classId
        if (b == 6 && a != 6) return decodeEndToEnd(a, confThreshold)

        // Raw YOLOv8 head: [4 + nc, anchors] (or the transposed variant)
        val attrsFirst = a <= 16 && b > 16
        val attrs = if (attrsFirst) a else if (b <= 16) b else min(a, b)
        val anchors = if (attrsFirst) b else max(a, b)
        return decodeRaw(anchors, attrs, attrsFirst, confThreshold)
    }

    private fun decodeEndToEnd(rows: Int, confThreshold: Float): List<Detection> {
        val out = ArrayList<Detection>()
        var xMax = 1f
        var yMax = 1f
        for (r in 0 until rows) {
            val base = r * 6
            xMax = max(xMax, max(raw(base), raw(base + 2)))
            yMax = max(yMax, max(raw(base + 1), raw(base + 3)))
        }
        val normalized = xMax <= 1.5f && yMax <= 1.5f
        val sx = if (normalized) inW.toFloat() else 1f
        val sy = if (normalized) inH.toFloat() else 1f

        for (r in 0 until rows) {
            val base = r * 6
            val score = raw(base + 4)
            if (score < confThreshold) continue
            val classId = raw(base + 5).roundToInt().coerceIn(0, LABELS.size - 1)
            out.add(
                Detection(
                    classId,
                    LABELS[classId],
                    score,
                    floatArrayOf(
                        raw(base) * sx,
                        raw(base + 1) * sy,
                        raw(base + 2) * sx,
                        raw(base + 3) * sy
                    )
                )
            )
        }
        return nms(out)
    }

    private fun decodeRaw(
        anchors: Int,
        attrs: Int,
        attrsFirst: Boolean,
        confThreshold: Float
    ): List<Detection> {
        val numClasses = min(max(attrs - 4, 0), LABELS.size)
        if (numClasses <= 0) return emptyList()

        fun value(attr: Int, anchor: Int): Float =
            if (attrsFirst) raw(attr * anchors + anchor) else raw(anchor * attrs + attr)

        // Collect raw candidates while tracking the largest coordinate so we can
        // detect models that emit normalized (0..1) boxes instead of input pixels.
        val classIds = ArrayList<Int>()
        val scores = ArrayList<Float>()
        val cxs = ArrayList<Float>()
        val cys = ArrayList<Float>()
        val ws = ArrayList<Float>()
        val hs = ArrayList<Float>()
        var maxCoord = 0f

        for (i in 0 until anchors) {
            var bestClass = -1
            var bestScore = confThreshold
            for (c in 0 until numClasses) {
                val s = value(4 + c, i)
                if (s > bestScore) {
                    bestScore = s
                    bestClass = c
                }
            }
            if (bestClass < 0) continue
            val cx = value(0, i)
            val cy = value(1, i)
            val w = value(2, i)
            val h = value(3, i)
            maxCoord = max(maxCoord, max(max(abs(cx), abs(cy)), max(abs(w), abs(h))))
            classIds.add(bestClass)
            scores.add(bestScore)
            cxs.add(cx)
            cys.add(cy)
            ws.add(w)
            hs.add(h)
        }

        // Normalized (0..1) boxes -> scale to input pixels before NMS.
        val normalized = maxCoord in 0.0001f..2.0f
        val sx = if (normalized) inW.toFloat() else 1f
        val sy = if (normalized) inH.toFloat() else 1f

        val out = ArrayList<Detection>(classIds.size)
        for (k in classIds.indices) {
            val cx = cxs[k] * sx
            val cy = cys[k] * sy
            val w = ws[k] * sx
            val h = hs[k] * sy
            val cls = classIds[k]
            out.add(
                Detection(
                    cls,
                    LABELS[cls],
                    scores[k],
                    floatArrayOf(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
                )
            )
        }
        return nms(out)
    }

    private fun nms(input: MutableList<Detection>): List<Detection> {
        if (input.isEmpty()) return emptyList()
        input.sortByDescending { it.confidence }
        val removed = BooleanArray(input.size)
        val kept = ArrayList<Detection>()
        for (i in input.indices) {
            if (removed[i]) continue
            val candidate = input[i]
            kept.add(candidate)
            if (kept.size >= MAX_DETECTIONS) break
            for (j in i + 1 until input.size) {
                if (removed[j]) continue
                val other = input[j]
                if (other.classId != candidate.classId) continue
                if (iou(candidate.box, other.box) > IOU_THRESHOLD) removed[j] = true
            }
        }
        return kept
    }

    private fun iou(a: FloatArray, b: FloatArray): Float {
        val x1 = max(a[0], b[0])
        val y1 = max(a[1], b[1])
        val x2 = min(a[2], b[2])
        val y2 = min(a[3], b[3])
        val interW = max(0f, x2 - x1)
        val interH = max(0f, y2 - y1)
        val inter = interW * interH
        if (inter <= 0f) return 0f
        val areaA = max(0f, a[2] - a[0]) * max(0f, a[3] - a[1])
        val areaB = max(0f, b[2] - b[0]) * max(0f, b[3] - b[1])
        val union = areaA + areaB - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun close() {
        try {
            interpreter.close()
        } catch (t: Throwable) {
            Log.w(TAG, "close failed", t)
        }
    }

    // --------------------------------------------------------------- box utils

    /**
     * Maps a box expressed in the 640-space Letterboxed input back to the
     * coordinates of the original [srcW] x [srcH] frame (for drawing).
     */
    fun mapBoxToFrame(box: FloatArray, srcW: Int, srcH: Int): FloatArray {
        val scale = min(inW / srcW.toFloat(), inH / srcH.toFloat())
        val newW = max(1, (srcW * scale).roundToInt())
        val newH = max(1, (srcH * scale).roundToInt())
        val dx = (inW - newW) / 2f
        val dy = (inH - newH) / 2f
        fun x(v: Float) = ((v - dx) / scale).coerceIn(0f, srcW.toFloat())
        fun y(v: Float) = ((v - dy) / scale).coerceIn(0f, srcH.toFloat())
        return floatArrayOf(x(box[0]), y(box[1]), x(box[2]), y(box[3]))
    }

    // ------------------------------------------------------------- model file

    /** Loads `best.tflite` (FP32) and falls back to the quantized model if absent. */
    private fun openModel(context: Context): MappedByteBuffer {
        return try {
            loadModel(context, MODEL_FILE_FP32)
        } catch (t: Throwable) {
            Log.w(TAG, "$MODEL_FILE_FP32 unavailable, falling back to $MODEL_FILE_FALLBACK", t)
            loadModel(context, MODEL_FILE_FALLBACK)
        }
    }

    /**
     * Builds the interpreter with maximum CPU threads plus XNNPACK / NNAPI
     * acceleration, degrading gracefully when a delegate is unsupported.
     */
    private fun buildInterpreter(model: MappedByteBuffer): Interpreter {
        val threads = Runtime.getRuntime().availableProcessors()
        val attempts = listOf(
            Interpreter.Options()
                .setNumThreads(threads)
                .setUseXNNPACK(true)
                .setUseNNAPI(true),
            Interpreter.Options()
                .setNumThreads(threads)
                .setUseXNNPACK(true),
            Interpreter.Options().setNumThreads(threads)
        )
        var last: Throwable? = null
        for (options in attempts) {
            try {
                return Interpreter(model, options)
            } catch (t: Throwable) {
                last = t
                Log.w(TAG, "interpreter init attempt failed", t)
            }
        }
        throw IllegalStateException("Unable to initialize TFLite interpreter", last)
    }

    private fun loadModel(context: Context, name: String): MappedByteBuffer {
        // `noCompress 'tflite'` guarantees the asset can be memory-mapped directly.
        context.assets.openFd(name).use { afd ->
            FileInputStream(afd.fileDescriptor).use { fis ->
                return fis.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    afd.startOffset,
                    afd.declaredLength
                )
            }
        }
    }
}
