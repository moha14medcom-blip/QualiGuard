package com.qualiguard.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Verdict returned by the Gemini multi-angle vision inspector. */
data class GeminiVerdict(
    val cartonPresent: Boolean,
    val deformed: Boolean,
    val hole: Boolean,
    val noStraw: Boolean,
    val reason: String
)

/**
 * Stage 2 of the hybrid engine: sends all 3 upright angles in a SINGLE request to
 * Google Gemini 2.5 Flash and parses its strict JSON verdict.
 */
object GeminiClient {

    /** Tried in order until one returns HTTP 200 (guards against 503/429/404 spikes). */
    private val MODELS = listOf(
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent",
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent",
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-lite-latest:generateContent"
    )

    private const val CONNECT_TIMEOUT_MS = 45_000
    private const val READ_TIMEOUT_MS = 45_000

    private const val PROMPT =
        "You are an industrial quality control vision inspector for Tetra Pak milk cartons. " +
            "Inspect these 3 camera angles of the SAME milk carton carefully. Rules: " +
            "1) If NO milk carton is visible in the images, set carton_present=false. " +
            "2) Check for ANY physical crushing, denting, bending, or structural damage -> deformed=true. " +
            "3) Check for ANY hole, tear, puncture, or leakage -> hole=true. " +
            "4) Check ONLY Image 1 (first) and Image 3 (last) for the plastic drinking straw attached to the carton: " +
            "if a straw IS clearly visible in Image 1 OR Image 3, set no_straw=false; " +
            "if NO straw is visible in BOTH Image 1 AND Image 3, set no_straw=true. " +
            "Return ONLY raw JSON with keys: {\"carton_present\": boolean, \"deformed\": boolean, " +
            "\"hole\": boolean, \"no_straw\": boolean, \"reason\": \"short English explanation\"}."

    /** Sends the 3 JPEG-encoded angles together and returns the parsed verdict. */
    fun inspect(jpegList: List<ByteArray>, apiKey: String): GeminiVerdict {
        val parts = JSONArray()
        parts.put(JSONObject().put("text", PROMPT))
        for (bytes in jpegList) {
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "image/jpeg").put("data", base64)
                )
            )
        }

        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.0)
                    .put("response_mime_type", "application/json")
            )
            .toString()

        return parse(post(body, apiKey))
    }

    private fun post(body: String, apiKey: String): String {
        var lastError = "All Gemini models failed"
        for (modelUrl in MODELS) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(modelUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("X-goog-api-key", apiKey.trim())
                }
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val code = connection.responseCode
                if (code == 200) {
                    return connection.inputStream.bufferedReader().use { it.readText() }
                }
                val errorBody = connection.errorStream
                    ?.bufferedReader()?.use { it.readText() }
                    .orEmpty()
                lastError = "HTTP $code: $errorBody"
                // Temporary high demand (503/429) or missing model (404) -> try the next model.
                if (code == 503 || code == 429 || code == 404) continue
                throw IllegalStateException(lastError)
            } finally {
                connection?.disconnect()
            }
        }
        throw IllegalStateException(lastError)
    }

    private fun parse(json: String): GeminiVerdict {
        val text = JSONObject(json)
            .optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text")
            .orEmpty()

        val verdict = JSONObject(extractJson(text))
        return GeminiVerdict(
            cartonPresent = verdict.optBoolean("carton_present", true),
            deformed = verdict.optBoolean("deformed", false),
            hole = verdict.optBoolean("hole", false),
            noStraw = verdict.optBoolean("no_straw", false),
            reason = verdict.optString("reason", "").trim()
        )
    }

    /** Strips any markdown fences / surrounding prose so only the JSON object remains. */
    private fun extractJson(text: String): String {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        return if (start >= 0 && end > start) text.substring(start, end + 1) else text
    }
}
