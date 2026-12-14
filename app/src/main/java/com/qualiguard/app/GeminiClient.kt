package com.qualiguard.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** Verdict returned by the Gemini multi-angle vision inspector. */
data class GeminiVerdict(
    val cartonPresent: Boolean,
    val deformed: Boolean,
    val hole: Boolean,
    val noStraw: Boolean,
    val noCarton: Boolean,
    val rejected: Boolean,
    val reason: String
)

object GeminiClient {
    private val MODELS = listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-flash-latest")
    private const val CONNECT_TIMEOUT_MS = 45_000
    private const val READ_TIMEOUT_MS = 45_000

    private val PROMPT = """
        You are an expert industrial quality-control inspector examining a Tetra Pak milk/juice carton photographed from 3 different angles.
        Examine ALL 3 images carefully before making any decision:
        
        Step 1 (Carton Presence): Is there a milk/juice carton clearly visible in the images? If the frame is empty or shows no carton, mark no_carton = true.
        Step 2 (Structural Shape - deformed): Inspect the edges, corners, top, and flat walls of the carton across all 3 angles. If ANY angle shows crushing, denting, squashing, bent corners, or caved-in walls, mark deformed = true.
        Step 3 (Drinking Straw - no_straw): Look for the wrapped plastic drinking straw glued to the back or side of the carton. Remember that a straw is only attached to ONE side of a carton—so if you can see the straw in AT LEAST ONE of the 3 images, mark no_straw = false. Mark no_straw = true ONLY if the straw is completely missing across ALL 3 angles.
        Step 4 (Surface Integrity - hole): Check for any puncture, tear, open seam, or liquid leak. If found, mark hole = true.

        Return ONLY a valid JSON object (no markdown, no extra text) with this exact structure:
        {
          "visual_summary": "Brief description of carton shape, straw visibility across angles, and surface condition",
          "no_carton": false,
          "deformed": false,
          "no_straw": false,
          "hole": false
        }
    """.trimIndent()

    fun inspect(jpegList: List<ByteArray>, apiKey: String): GeminiVerdict {
        require(jpegList.size == 3) { "Gemini inspection requires exactly 3 images" }
        val parts = JSONArray()
        jpegList.forEachIndexed { index, bytes ->
            parts.put(JSONObject().put("text", "Angle ${index + 1} photo:"))
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                )
            )
        }
        parts.put(JSONObject().put("text", PROMPT))

        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.1)
                    .put("responseMimeType", "application/json")
            )
            .toString()

        return parse(post(body, apiKey))
    }

    private fun post(body: String, apiKey: String): String {
        val cleanKey = apiKey.trim()
        val encodedKey = URLEncoder.encode(cleanKey, "UTF-8")
        var lastError = "All Gemini models failed"

        for (model in MODELS) {
            for (attempt in 0..2) {
                var connection: HttpURLConnection? = null
                try {
                    val url = "https://googleapis.com"
                    connection = (URL(url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("X-goog-api-key", cleanKey)
                    }
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    val code = connection.responseCode
                    if (code == HttpURLConnection.HTTP_OK) {
                        return connection.inputStream.bufferedReader().use { it.readText() }
                    }
                    val error = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    lastError = "HTTP $code: $error"
                    if (code != 503 && code != 429) {
                        if (code == 404) break
                        throw IllegalStateException(lastError)
                    }
                } finally {
                    connection?.disconnect()
                }
                if (attempt < 2) Thread.sleep(500L shl attempt)
            }
        }
        throw IllegalStateException(lastError)
    }

    private fun parse(json: String): GeminiVerdict {
        val parts = JSONObject(json).optJSONArray("candidates")
            ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw IllegalStateException("Gemini response has no candidate text")

        val rawText = (0 until parts.length())
            .mapNotNull { parts.optJSONObject(it)?.optString("text")?.takeIf(String::isNotBlank) }
            .joinToString("\n")
            .trim()

        // استخراج كائن JSON بأمان حتى لو أضاف النموذج علامات Markdown
        val startIdx = rawText.indexOf('{')
        val endIdx = rawText.lastIndexOf('}')
        if (startIdx == -1 || endIdx <= startIdx) {
            throw IllegalStateException("Invalid JSON from Gemini: $rawText")
        }
        val obj = JSONObject(rawText.substring(startIdx, endIdx + 1))

        val noCarton = obj.optBoolean("no_carton", false)
        val deformed = obj.optBoolean("deformed", false)
        val noStraw = obj.optBoolean("no_straw", false)
        val hole = obj.optBoolean("hole", false)
        val summary = obj.optString("visual_summary", "").trim()

        val detected = mutableListOf<String>()
        if (noCarton) detected.add("no_carton")
        if (deformed) detected.add("deformed")
        if (noStraw) detected.add("no_straw")
        if (hole) detected.add("hole")

        val rejected = detected.isNotEmpty()
        val finalReason = when {
            summary.isNotBlank() -> summary
            rejected -> detected.joinToString(", ").uppercase(Locale.US)
            else -> "Intact carton with straw"
        }

        return GeminiVerdict(
            cartonPresent = !noCarton,
            deformed = deformed,
            hole = hole,
            noStraw = noStraw,
            noCarton = noCarton,
            rejected = rejected,
            reason = finalReason
        )
    }
}
