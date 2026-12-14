package com.qualiguard.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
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
    private val MODELS = listOf("gemini-2.5-flash", "gemini-2.0-flash")
    private const val CONNECT_TIMEOUT_MS = 45_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val PROMPT = "You are an industrial quality control vision inspector for Tetra Pak milk cartons. " +
        "Inspect all 3 photos of the same milk carton together, checking every angle. " +
        "Reply with exactly one line in this format: VERDICT: PASS or REJECT | DEFECTS: none OR comma-separated list from [deformed, no_straw, hole, no_carton] | NOTE: short 5-word visual reason. " +
        "Visual rules: deformed means any dent, crush, bent corner, or squashed side in ANY of the 3 photos; MUST include deformed and REJECT. " +
        "no_straw only if NO straw is visible in ANY of the 3 photos; if a straw appears in even 1 photo, do NOT mark no_straw. " +
        "hole means any puncture, tear, or leak; MUST include hole and REJECT. " +
        "no_carton means no milk carton is visible in the photos; MUST include no_carton and REJECT. " +
        "Reject for any listed defect; otherwise PASS. Do not add any other text or line breaks."

    private val verdictPattern = Regex("""\bVERDICT\s*:\s*(PASS|REJECT)\b""", RegexOption.IGNORE_CASE)
    private val defectsPattern = Regex("""\bDEFECTS\s*:\s*([^|\r\n]+)""", RegexOption.IGNORE_CASE)
    private val notePattern = Regex("""\bNOTE\s*:\s*([^|\r\n]*)""", RegexOption.IGNORE_CASE)
    private val allowedDefects = setOf("deformed", "no_straw", "hole", "no_carton")

    fun inspect(jpegList: List<ByteArray>, apiKey: String): GeminiVerdict {
        require(jpegList.size == 3) { "Gemini inspection requires exactly 3 images" }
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
                JSONObject().put("temperature", 0.0)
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
        val parts = JSONObject(json).optJSONArray("candidates")
            ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw IllegalStateException("Gemini response has no candidate text")
        val text = (0 until parts.length())
            .mapNotNull { parts.optJSONObject(it)?.optString("text")?.takeIf(String::isNotBlank) }
            .joinToString(" ")
        val verdict = verdictPattern.find(text)?.groupValues?.get(1)
            ?: throw IllegalStateException("Gemini response is missing a valid VERDICT")
        val defectsText = defectsPattern.find(text)?.groupValues?.get(1)?.trim()
            ?: throw IllegalStateException("Gemini response is missing DEFECTS")
        val note = notePattern.find(text)?.groupValues?.get(1)?.trim()
            ?.takeIf(String::isNotBlank)
            ?: throw IllegalStateException("Gemini response is missing NOTE")
        val defects = if (defectsText.equals("none", ignoreCase = true)) {
            emptySet()
        } else {
            defectsText.split(',').map { it.trim().lowercase(Locale.US) }.toSet().also {
                if (it.isEmpty() || !allowedDefects.containsAll(it)) {
                    throw IllegalStateException("Gemini response contains an invalid DEFECTS value")
                }
            }
        }
        return GeminiVerdict(
            cartonPresent = "no_carton" !in defects,
            deformed = "deformed" in defects,
            hole = "hole" in defects,
            noStraw = "no_straw" in defects,
            noCarton = "no_carton" in defects,
            rejected = verdict.equals("REJECT", ignoreCase = true),
            reason = note
        )
    }
}
