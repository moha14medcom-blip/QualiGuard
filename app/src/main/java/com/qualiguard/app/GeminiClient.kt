package com.qualiguard.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Verdict returned by the Gemini multi-angle vision inspector. */
data class GeminiVerdict(
    val cartonPresent: Boolean,
    val deformed: Boolean,
    val hole: Boolean,
    val noStraw: Boolean,
    val noCarton: Boolean,
    val reason: String
)

object GeminiClient {
    private val MODELS = listOf("gemini-2.5-flash", "gemini-2.0-flash")
    private const val CONNECT_TIMEOUT_MS = 45_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val PROMPT = """You are inspecting a milk/juice carton photographed from 3 different angles. Look carefully at all 3 images together and answer in pure JSON ONLY (no markdown): {"carton_present": true/false, "deformed": true/false, "no_straw": true/false, "hole": true/false, "reason": "short explanation"}. Rules: 1) "deformed" = true if the carton body, corners, or walls look crushed, dented, bent, or squashed in ANY image. 2) "no_straw" = true ONLY if there is NO drinking straw visible on the carton in ANY of the 3 images (if you see a straw on even ONE angle, "no_straw" MUST be false). 3) "hole" = true if there is any puncture, tear, or leak."""

    fun inspect(jpegList: List<ByteArray>, apiKey: String): GeminiVerdict {
        val parts = JSONArray().put(JSONObject().put("text", PROMPT))
        jpegList.forEachIndexed { index, bytes ->
            parts.put(JSONObject().put("text", "Image ${index + 1} (Angle ${index + 1}):"))
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "image/jpeg")
                        .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                )
            )
        }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.1)
                    .put("maxOutputTokens", 512)
            ).toString()
        return parse(post(body, apiKey))
    }

    private fun post(body: String, apiKey: String): String {
        var lastError = "All Gemini models failed"
        for (model in MODELS) {
            for (attempt in 0..2) {
                var connection: HttpURLConnection? = null
                try {
                    val encodedKey = URLEncoder.encode(apiKey.trim(), "UTF-8")
                    val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$encodedKey"
                    connection = (URL(url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"; connectTimeout = CONNECT_TIMEOUT_MS; readTimeout = READ_TIMEOUT_MS; doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("X-goog-api-key", apiKey.trim())
                    }
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    val code = connection.responseCode
                    if (code == HttpURLConnection.HTTP_OK) return connection.inputStream.bufferedReader().use { it.readText() }
                    val error = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    lastError = "HTTP $code: $error"
                    if (code != 503 && code != 429) {
                        if (code == 404) break
                        throw IllegalStateException(lastError)
                    }
                } finally { connection?.disconnect() }
                if (attempt < 2) Thread.sleep(500L shl attempt)
            }
        }
        throw IllegalStateException(lastError)
    }

    private fun parse(json: String): GeminiVerdict {
        val text = JSONObject(json).optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)?.optString("text").orEmpty()
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        val verdict = JSONObject(if (start >= 0 && end > start) text.substring(start, end + 1) else text)
        val cartonPresent = verdict.optBoolean("carton_present", false)
        return GeminiVerdict(
            cartonPresent = cartonPresent,
            deformed = verdict.optBoolean("deformed", false),
            hole = verdict.optBoolean("hole", false),
            noStraw = verdict.optBoolean("no_straw", false),
            noCarton = !cartonPresent,
            reason = verdict.optString("reason")
        )
    }
}
