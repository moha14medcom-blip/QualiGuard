package com.qualiguard.app

import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * On-device OCR + expiry-date validation using ML Kit Text Recognition.
 */
class DateVerifier {

    companion object {
        private const val TAG = "QualiGuard/Date"
        private const val OCR_TIMEOUT_SECONDS = 30L

        /** YYYY/MM/DD, YYYY.MM.DD, YYYY-MM-DD */
        private val YEAR_FIRST = Regex("""(?<!\d)(\d{4})[/.\-](\d{1,2})[/.\-](\d{1,2})(?!\d)""")

        /** DD/MM/YYYY, DD.MM.YYYY, DD-MM-YYYY, DD/MM/YY, DD.MM.YY */
        private val DAY_FIRST = Regex("""(?<!\d)(\d{1,2})[/.\-](\d{1,2})[/.\-](\d{2,4})(?!\d)""")
    }

    private val recognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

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
        val found = LinkedHashSet<LocalDate>()

        YEAR_FIRST.findAll(text).forEach { m ->
            toDate(m.groupValues[1], m.groupValues[2], m.groupValues[3])?.let { found.add(it) }
        }
        DAY_FIRST.findAll(text).forEach { m ->
            toDate(normalizeYear(m.groupValues[3]), m.groupValues[2], m.groupValues[1])?.let {
                found.add(it)
            }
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
}
