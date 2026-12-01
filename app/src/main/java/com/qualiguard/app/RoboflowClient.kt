package com.qualiguard.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** A single detection returned by the Roboflow workflow (center-based box, image pixels). */
data class Prediction(
    val label: String,
    val confidence: Float,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float
)

/**
 * Client for the user's deployed Roboflow Serverless Workflow.
 *
 * Sends a Base64 JPEG and recursively extracts every `predictions` array from
 * the response, so it is compatible regardless of the workflow output node name.
 */
object RoboflowClient {

    const val API_KEY = "O107chxrWbNFKExETwXF"

    private const val ENDPOINT =
        "https://serverless.roboflow.com/qualiguard/workflows/qualiguard-1-rfdetr-small-t1-vqualiguard-1-rfdetr-small-t1-logic"

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 45_000

    /** Encodes [jpegBytes] as Base64 and runs the workflow, returning all predictions. */
    fun detect(jpegBytes: ByteArray): List<Prediction> {
        val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val body = JSONObject().apply {
            put("api_key", API_KEY)
            put(
                "inputs",
                JSONObject().put(
                    "image",
                    JSONObject().put("type", "base64").put("value", base64)
                )
            )
        }.toString()

        val response = post(body)
        return parsePredictions(response)
    }

    private fun post(body: String): String {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $API_KEY")
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally {
            connection?.disconnect()
        }
    }

    // ------------------------------------------------------------- JSON parsing

    /** Recursively walks the JSON tree and collects every object inside a `predictions` array. */
    private fun parsePredictions(json: String): List<Prediction> {
        val out = ArrayList<Prediction>()
        if (json.isBlank()) return out
        val root = try {
            JSONObject(json)
        } catch (_: JSONException) {
            try {
                JSONArray(json)
            } catch (_: JSONException) {
                return out
            }
        }
        walk(root, out)
        return out
    }

    private fun walk(value: Any?, out: MutableList<Prediction>) {
        when (value) {
            is JSONObject -> {
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val child = value.opt(key)
                    if (key == "predictions" && child is JSONArray) {
                        collect(child, out)
                    } else {
                        walk(child, out)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until value.length()) walk(value.opt(i), out)
            }
        }
    }

    private fun collect(array: JSONArray, out: MutableList<Prediction>) {
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val label = obj.optString("class", obj.optString("label", ""))
            if (label.isEmpty()) continue
            out.add(
                Prediction(
                    label = label,
                    confidence = obj.optDouble("confidence", 0.0).toFloat(),
                    x = obj.optDouble("x", 0.0).toFloat(),
                    y = obj.optDouble("y", 0.0).toFloat(),
                    width = obj.optDouble("width", 0.0).toFloat(),
                    height = obj.optDouble("height", 0.0).toFloat()
                )
            )
        }
    }
}
