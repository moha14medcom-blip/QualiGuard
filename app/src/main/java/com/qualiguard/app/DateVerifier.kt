package com.qualiguard.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * On-device OCR + expiry-date validation using ML Kit Text Recognition.
 *
 * Egyptian milk cartons frequently print dates with Arabic-Indic / Persian
 * numerals or faint dot-matrix ink, often at an angle. This verifier therefore:
 *  1. Normalizes Arabic-Indic (٠-٩) and Persian (۰-۹) digits to ASCII 0-9.
 *  2. Runs OCR over several preprocessing passes (full frame, contrast-enhanced
 *     center-crop, then 90°/270° rotations) until a date is found.
 *  3. Parses flexible expiry formats (DD/MM/YYYY, DD.MM.YYYY, DD-MM-YY,
 *     DD MM YYYY, and MM/YYYY).
 */
class DateVerifier {

    companion object {
        private const val TAG = "QualiGuard/Date"
        private const val OCR_TIMEOUT_SECONDS = 30L

        /** Fraction of the original frame kept by the center crop. */
        private const val CROP_FRACTION = 0.72f

        /** YYYY/MM/DD, YYYY.MM.DD, YYYY-MM-DD */
        private val YEAR_FIRST =
            Regex("""(?<!\d)(\d{4})[/.\-](\d{1,2})[/.\-](\d{1,2})(?!\d)""")

        /** DD/MM/YYYY, DD.MM.YYYY, DD-MM-YYYY, DD/MM/YY, DD.MM.YY */
        private val DAY_FIRST =
            Regex("""(?<!\d)(\d{1,2})[/.\-](\d{1,2})[/.\-](\d{2,4})(?!\d)""")

        /** DD MM YYYY (space separated) */
        private val SPACE_DAY_FIRST =
            Regex("""(?<!\d)(\d{1,2})\s+(\d{1,2})\s+(\d{2,4})(?!\d)""")

        /**
         * MM/YYYY (month + year only, common on cartons). The negative lookbehind
         * prevents it from matching the tail of an already-parsed full date.
         */
        private val MONTH_YEAR =
            Regex("""(?<![\d/.\-])(\d{1,2})[/.\-](\d{4})(?!\d)""")

        /** Maps Arabic-Indic (U+0660..U+0669) and Persian (U+06F0..U+06F9) digits. */
        private fun normalizeDigits(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in text) {
                when (ch) {
                    in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - 0x0660)))
                    in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - 0x06F0)))
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }
    }

    private val recognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    /**
     * Multi-pass expiry scan. Returns every date found (deduplicated, in order),
     * or an empty list when nothing could be read.
     *
     * Runs ML Kit OCR on the raw frame plus contrast-boosted 0°, 90° and 270°
     * variants so sideways / faint dot-matrix expiry prints are caught.
     */
    fun scan(bitmap: Bitmap): List<LocalDate> {
        val found = LinkedHashSet<LocalDate>()

        // 0° — raw full frame.
        found.addAll(findDates(recognize(bitmap)))

        // 0° contrast-boosted, plus its center crop (small printed dates).
        val enhanced = enhance(bitmap)
        val temps = ArrayList<Bitmap>(3)
        try {
            found.addAll(findDates(recognize(enhanced)))

            val cropped = centerCrop(enhanced, CROP_FRACTION)
            temps.add(cropped)
            found.addAll(findDates(recognize(cropped)))

            // 90° / 270° — sideways prints, contrast boosted.
            for (angle in intArrayOf(90, 270)) {
                val rotated = rotate(enhanced, angle)
                temps.add(rotated)
                found.addAll(findDates(recognize(rotated)))
            }
        } finally {
            recycle(enhanced)
            temps.forEach { recycle(it) }
        }

        return found.toList()
    }

    /** Returns all text found in [bitmap], or an empty string when OCR fails. */
    fun recognize(bitmap: Bitmap): String {
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val result = Tasks.await(recognizer.process(image), OCR_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            result.text
        } catch (t: Throwable) {
            Log.w(TAG, "OCR failed", t)
            ""
        }
    }

    /** Parses every supported date pattern out of [text] (deduplicated, in order found). */
    fun findDates(text: String): List<LocalDate> {
        if (text.isBlank()) return emptyList()
        val normalized = normalizeDigits(text)
        val found = LinkedHashSet<LocalDate>()

        YEAR_FIRST.findAll(normalized).forEach { m ->
            toDate(m.groupValues[1], m.groupValues[2], m.groupValues[3])?.let { found.add(it) }
        }
        DAY_FIRST.findAll(normalized).forEach { m ->
            toDate(normalizeYear(m.groupValues[3]), m.groupValues[2], m.groupValues[1])?.let {
                found.add(it)
            }
        }
        SPACE_DAY_FIRST.findAll(normalized).forEach { m ->
            toDate(normalizeYear(m.groupValues[3]), m.groupValues[2], m.groupValues[1])?.let {
                found.add(it)
            }
        }
        MONTH_YEAR.findAll(normalized).forEach { m ->
            toMonthYear(m.groupValues[2], m.groupValues[1])?.let { found.add(it) }
        }
        return found.toList()
    }

    fun close() {
        try {
            recognizer.close()
        } catch (t: Throwable) {
            Log.w(TAG, "close failed", t)
        }
    }

    // ------------------------------------------------------------- date parsing

    private fun normalizeYear(raw: String): String =
        if (raw.length == 2) (raw.toIntOrNull()?.plus(2000))?.toString() ?: raw else raw

    private fun toDate(year: String, month: String, day: String): LocalDate? {
        return try {
            val y = year.toInt()
            val m = month.toInt()
            val d = day.toInt()
            if (y < 1970 || y > 2100 || m !in 1..12 || d !in 1..31) return null
            LocalDate.of(y, m, d)
        } catch (t: Throwable) {
            null
        }
    }

    /** MM/YYYY is treated as expiring on the last day of that month. */
    private fun toMonthYear(year: String, month: String): LocalDate? {
        return try {
            val y = year.toInt()
            val m = month.toInt()
            if (y < 1970 || y > 2100 || m !in 1..12) return null
            LocalDate.of(y, m, 1).withDayOfMonth(LocalDate.of(y, m, 1).lengthOfMonth())
        } catch (t: Throwable) {
            null
        }
    }

    // ----------------------------------------------------------- image helpers

    /** Returns a contrast-boosted copy of [src] (caller owns the returned bitmap). */
    private fun enhance(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        // Boost contrast and slightly desaturate: helps faint dot-matrix ink.
        val cm = ColorMatrix(
            floatArrayOf(
                1.7f, 0f, 0f, 0f, -55f,
                0f, 1.7f, 0f, 0f, -55f,
                0f, 0f, 1.7f, 0f, -55f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        paint.colorFilter = ColorMatrixColorFilter(cm)
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    /** Returns a centered crop keeping [fraction] of the source dimensions. */
    private fun centerCrop(src: Bitmap, fraction: Float): Bitmap {
        val w = max(1, (src.width * fraction).toInt())
        val h = max(1, (src.height * fraction).toInt())
        val x = (src.width - w) / 2
        val y = (src.height - h) / 2
        val safeX = x.coerceIn(0, max(0, src.width - w))
        val safeY = y.coerceIn(0, max(0, src.height - h))
        return Bitmap.createBitmap(src, safeX, safeY, w, h)
    }

    /** Returns [src] rotated clockwise by [degrees] (caller owns the result). */
    private fun rotate(src: Bitmap, degrees: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    private fun recycle(bitmap: Bitmap?) {
        try {
            bitmap?.recycle()
        } catch (t: Throwable) {
            Log.w(TAG, "recycle failed", t)
        }
    }
}
