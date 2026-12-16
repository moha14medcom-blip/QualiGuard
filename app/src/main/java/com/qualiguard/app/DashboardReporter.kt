package com.qualiguard.app

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DashboardReporter {
    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor()

    fun report(
        status: String,
        reason: String,
        weight: Double?,
        endpoint: String = DEFAULT_ENDPOINT,
        onLogged: (Boolean) -> Unit = {}
    ) {
        val defects = listOf("deformed", "no_straw", "hole", "no_carton")
            .filter { Regex("\\b${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(reason) }
            .toMutableList()
        val measuredWeight = weight?.takeIf { it > 0.0 }
        if (measuredWeight != null && measuredWeight < 215.0 && "underweight" !in defects) defects.add("underweight")
        if (measuredWeight != null && measuredWeight > 220.0 && "overweight" !in defects) defects.add("overweight")
        val defect = defects.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "none"
        val weightPass = measuredWeight != null && measuredWeight in 215.0..220.0
        val normalizedStatus = if (status == "PASS" && weightPass) "PASS" else "REJECT"
        val weightStatus = when {
            measuredWeight == null -> "UNWEIGHED_OR_TOO_LIGHT"
            measuredWeight < 215.0 -> "UNDERWEIGHT"
            measuredWeight > 220.0 -> "OVERWEIGHT"
            else -> "IN_RANGE"
        }
        val timestamp = Date()
        val payload = JSONObject()
            .put("carton_id", "QG-${timestamp.time}")
            .put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(timestamp))
            .put("status", normalizedStatus)
            .put("defect", defect)
            .put("defects", JSONArray(defects))
            .put("weight", measuredWeight ?: JSONObject.NULL)
            .put("weight_status", weightStatus)
            .put("verdict", normalizedStatus)
            .put("actuator", if (normalizedStatus == "PASS") "SERVO_PASS" else "SERVO_REJECT")
            .put("tx_command", if (normalizedStatus == "PASS") "SERVO_PASS" else "SERVO_REJECT")
            .toString()
        executor.execute {
            var conn: HttpURLConnection? = null
            var passed = false
            try {
                conn = URL(firebaseEndpoint(endpoint)).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.connectTimeout = 8000; conn.readTimeout = 8000; conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val responseCode = conn.responseCode
                if (responseCode !in 200..299) {
                    Log.w(TAG, "Dashboard reporting failed with HTTP $responseCode")
                } else {
                    passed = normalizedStatus == "PASS"
                }
            } catch (e: Exception) {
                Log.w(TAG, "Dashboard reporting failed", e)
            } finally {
                conn?.disconnect()
                try {
                    onLogged(passed)
                } finally {
                    executor.shutdown()
                }
            }
        }
    }

    private fun firebaseEndpoint(endpoint: String): String {
        val trimmed = endpoint.trimEnd('/')
        val queryIndex = trimmed.indexOf('?')
        val path = if (queryIndex >= 0) trimmed.substring(0, queryIndex) else trimmed
        val query = if (queryIndex >= 0) trimmed.substring(queryIndex) else ""
        val factoryPath = when {
            path.endsWith("/pending_inspections.json", ignoreCase = true) ->
                path.dropLast("/pending_inspections.json".length) + "/factory_logs.json"
            path.endsWith(".json", ignoreCase = true) -> path
            else -> "$path/factory_logs.json"
        }
        return factoryPath + query
    }

    companion object {
        const val DEFAULT_ENDPOINT = "https://qualiguard-23efd-default-rtdb.firebaseio.com/factory_logs.json"
        private const val TAG = "DashboardReporter"
    }
}
