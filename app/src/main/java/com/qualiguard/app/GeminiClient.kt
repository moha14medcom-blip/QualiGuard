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
    val expiredDate: Boolean,
    val noCarton: Boolean,
    val reason: String
)

object GeminiClient {
    private val MODELS = listOf("gemini-flash-latest", "gemini-2.5-flash", "gemini-2.5-flash-lite")
    private const val CONNECT_TIMEOUT_MS = 45_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val PROMPT = "You are an industrial quality control vision inspector for Tetra Pak milk cartons. " +
        "Inspect all 3 camera angles of the SAME milk carton carefully and combine evidence across angles. " +
        "List ALL defects present, not just the most obvious one. Crushing, denting, bending, or structural damage means deformed=true. " +
        "Any hole, tear, puncture, or leakage means hole=true. Check every angle for a straw; set no_straw=true only when absent in all visible angles. " +
        "Read the printed expiration date when visible; set expired_date=true only when it is expired or invalid. " +
        "If no milk carton is visible in any angle, set carton_present=false and no_carton=true. " +
        "Return ONLY JSON: {\"carton_present\":boolean,\"deformed\":boolean,\"hole\":boolean,\"no_straw\":boolean,\"expired_date\":boolean,\"no_carton\":boolean,\"defects\":[\"deformed\",\"hole\",\"no_straw\",\"expired_date\",\"no_carton\"],\"reason\":\"short English explanation\"}. " +
        "The defects array must contain every applicable defect code and no others."

    fun inspect(jpegList: List<ByteArray>, apiKey: String): GeminiVerdict {
        val parts = JSONArray().put(JSONObject().put("text", PROMPT))
        jpegList.forEach { bytes -> parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)))) }
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", JSONObject().put("temperature", 0.0).put("response_mime_type", "application/json")).toString()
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
        val defects = verdict.optJSONArray("defects") ?: JSONArray()
        val listed = (0 until defects.length()).map { defects.optString(it).trim().lowercase() }.toSet()
        val cartonPresent = verdict.optBoolean("carton_present", !verdict.optBoolean("no_carton", false))
        val noCarton = verdict.optBoolean("no_carton", false) || !cartonPresent || "no_carton" in listed
        return GeminiVerdict(
            cartonPresent = cartonPresent,
            deformed = verdict.optBoolean("deformed", false) || "deformed" in listed,
            hole = verdict.optBoolean("hole", false) || "hole" in listed,
            noStraw = verdict.optBoolean("no_straw", false) || "no_straw" in listed,
            expiredDate = verdict.optBoolean("expired_date", false) || "expired_date" in listed,
            noCarton = noCarton,
            reason = verdict.optString("reason", "").trim()
        )
    }
}
