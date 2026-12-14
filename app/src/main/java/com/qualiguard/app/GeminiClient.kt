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
    val noCarton: Boolean,
    val reason: String
)

object GeminiClient {
    private val MODELS = listOf("gemini-2.5-flash", "gemini-flash-latest", "gemini-2.5-flash-lite")
    private const val CONNECT_TIMEOUT_MS = 45_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val PROMPT = "You are an industrial quality control vision inspector for Tetra Pak milk cartons. " +
        "Inspect all 3 images of the same carton and combine evidence across all angles. " +
        "Report brief factual observations in shape_check, straw_check, and surface_check. " +
        "A carton is deformed if ANY angle shows a dent, crush, collapsed corner, or structural deformation, even if a straw is attached. " +
        "is_no_straw is true ONLY when NO drinking straw is visible in ANY of the 3 images. " +
        "A straw is attached to only one side, so if it is visible in even ONE image, is_no_straw MUST be false. " +
        "has_hole is true if ANY angle shows a puncture, tear, or leak. " +
        "carton_present is true if a milk or juice carton is visible in the frames. Do not infer one defect from another."

    private val RESPONSE_SCHEMA = JSONObject()
        .put("type", "OBJECT")
        .put(
            "properties",
            JSONObject()
                .put("shape_check", JSONObject().put("type", "STRING"))
                .put("straw_check", JSONObject().put("type", "STRING"))
                .put("surface_check", JSONObject().put("type", "STRING"))
                .put("carton_present", JSONObject().put("type", "BOOLEAN"))
                .put("is_deformed", JSONObject().put("type", "BOOLEAN"))
                .put("is_no_straw", JSONObject().put("type", "BOOLEAN"))
                .put("has_hole", JSONObject().put("type", "BOOLEAN"))
        )
        .put(
            "propertyOrdering",
            JSONArray().put("shape_check").put("straw_check").put("surface_check")
                .put("carton_present").put("is_deformed").put("is_no_straw").put("has_hole")
        )
        .put(
            "required",
            JSONArray().put("shape_check").put("straw_check").put("surface_check")
                .put("carton_present").put("is_deformed").put("is_no_straw").put("has_hole")
        )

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
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", RESPONSE_SCHEMA)
            ).toString()
        return parse(post(body, apiKey))
    }

    private fun post(body: String, apiKey: String): String {
        var lastError = "All Gemini models failed"
        for (model in MODELS) {
            for (attempt in 0..2) {
                var connection: HttpURLConnection? = null
                try {
                    val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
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
        val reason = listOf(
            verdict.optString("shape_check").takeIf { it.isNotBlank() }?.let { "Shape: $it" },
            verdict.optString("straw_check").takeIf { it.isNotBlank() }?.let { "Straw: $it" },
            verdict.optString("surface_check").takeIf { it.isNotBlank() }?.let { "Surface: $it" }
        ).filterNotNull().joinToString(" ")
        return GeminiVerdict(
            cartonPresent = cartonPresent,
            deformed = verdict.optBoolean("is_deformed", false),
            hole = verdict.optBoolean("has_hole", false),
            noStraw = verdict.optBoolean("is_no_straw", false),
            noCarton = !cartonPresent,
            reason = reason
        )
    }
}
