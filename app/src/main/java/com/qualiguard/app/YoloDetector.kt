package com.qualiguard.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

data class Detection(
    val classId: Int,
    val label: String,
    val confidence: Float,
    val box: RectF
)

class YoloDetector(context: Context) {

    private val interpreter: Interpreter
    private val labels = listOf("deformed", "good", "hole", "no_straw")
    private val inputSize = 640
    private val isNchw: Boolean
    private val outputTransposed: Boolean
    private val numElements: Int
    private val numAnchors: Int

    init {
        val modelName = try {
            context.assets.open("best.tflite").close()
            "best.tflite"
        } catch (_: Exception) {
            "best_w8a32.tflite"
        }

        val options = Interpreter.Options().apply {
            setNumThreads(Runtime.getRuntime().availableProcessors())
        }
        interpreter = Interpreter(loadModelFile(context, modelName), options)

        val inShape = interpreter.getInputTensor(0).shape()
        isNchw = (inShape.size == 4 && inShape.get(1) == 3)

        val outShape = interpreter.getOutputTensor(0).shape()
        val dim1 = outShape.get(1)
        val dim2 = outShape.get(2)
        if (dim1 < dim2) {
            outputTransposed = true
            numElements = dim1
            numAnchors = dim2
        } else {
            outputTransposed = false
            numAnchors = dim1
            numElements = dim2
        }
    }

    private fun loadModelFile(context: Context, path: String): MappedByteBuffer {
        val fd = context.assets.openFd(path)
        val fis = FileInputStream(fd.fileDescriptor)
        return fis.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
    }

    private fun letterboxBitmap(src: Bitmap): Bitmap {
        val scale = min(inputSize.toFloat() / src.width, inputSize.toFloat() / src.height)
        val newW = max(1, (src.width * scale).toInt())
        val newH = max(1, (src.height * scale).toInt())
        val resized = Bitmap.createScaledBitmap(src, newW, newH, true)

        val output = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawColor(Color.rgb(114, 114, 114))
        val dx = (inputSize - newW) / 2f
        val dy = (inputSize - newH) / 2f
        canvas.drawBitmap(resized, dx, dy, null)
        return output
    }

    fun detect(bitmap: Bitmap, confThreshold: Float = 0.45f, iouThreshold: Float = 0.45f): List<Detection> {
        val padded = letterboxBitmap(bitmap)
        val byteBuffer = ByteBuffer.allocateDirect(4 * 3 * inputSize * inputSize).apply {
            order(ByteOrder.nativeOrder())
        }

        val pixels = IntArray(inputSize * inputSize)
        padded.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)

        if (isNchw) {
            val channelSize = inputSize * inputSize
            for (i in 0 until channelSize) {
                val p = pixels.get(i)
                byteBuffer.putFloat(i * 4, ((p shr 16) and 0xFF) / 255.0f)
                byteBuffer.putFloat((channelSize + i) * 4, ((p shr 8) and 0xFF) / 255.0f)
                byteBuffer.putFloat((2 * channelSize + i) * 4, (p and 0xFF) / 255.0f)
            }
        } else {
            for (i in pixels.indices) {
                val p = pixels.get(i)
                byteBuffer.putFloat(((p shr 16) and 0xFF) / 255.0f)
                byteBuffer.putFloat(((p shr 8) and 0xFF) / 255.0f)
                byteBuffer.putFloat((p and 0xFF) / 255.0f)
            }
        }
        byteBuffer.rewind()

        val outputArray = if (outputTransposed) {
            Array(1) { Array(numElements) { FloatArray(numAnchors) } }
        } else {
            Array(1) { Array(numAnchors) { FloatArray(numElements) } }
        }

        interpreter.run(byteBuffer, outputArray)

        val candidates = mutableListOf<Detection>()
        val numClasses = min(labels.size, numElements - 4)
        val batch0 = outputArray.get(0)

        for (a in 0 until numAnchors) {
            var maxScore = 0f
            var bestClass = -1
            for (c in 0 until numClasses) {
                val score = if (outputTransposed) {
                    batch0.get(4 + c).get(a)
                } else {
                    batch0.get(a).get(4 + c)
                }
                if (score > maxScore) {
                    maxScore = score
                    bestClass = c
                }
            }
            if (maxScore >= confThreshold && bestClass >= 0) {
                var cx = if (outputTransposed) batch0.get(0).get(a) else batch0.get(a).get(0)
                var cy = if (outputTransposed) batch0.get(1).get(a) else batch0.get(a).get(1)
                var w = if (outputTransposed) batch0.get(2).get(a) else batch0.get(a).get(2)
                var h = if (outputTransposed) batch0.get(3).get(a) else batch0.get(a).get(3)

                if (w <= 2.0f && h <= 2.0f) {
                    cx *= inputSize
                    cy *= inputSize
                    w *= inputSize
                    h *= inputSize
                }

                val left = cx - w / 2f
                val top = cy - h / 2f
                candidates.add(Detection(bestClass, labels.get(bestClass), maxScore, RectF(left, top, left + w, top + h)))
            }
        }

        return applyNMS(candidates, iouThreshold)
    }

    private fun applyNMS(detections: List<Detection>, iouThreshold: Float): List<Detection> {
        val sorted = detections.sortedByDescending { it.confidence }.toMutableList()
        val selected = mutableListOf<Detection>()
        while (sorted.isNotEmpty()) {
            val current = sorted.removeAt(0)
            selected.add(current)
            val it = sorted.iterator()
            while (it.hasNext()) {
                val next = it.next()
                if (calculateIoU(current.box, next.box) > iouThreshold) {
                    it.remove()
                }
            }
        }
        return selected
    }

    private fun calculateIoU(a: RectF, b: RectF): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        val interArea = max(0f, interRight - interLeft) * max(0f, interBottom - interTop)
        val unionArea = a.width() * a.height() + b.width() * b.height() - interArea
        return if (unionArea <= 0f) 0f else interArea / unionArea
    }
}
