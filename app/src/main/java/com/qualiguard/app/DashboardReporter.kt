package com.qualiguard.app

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class DashboardReporter(context: Context) {
    private val prefs = context.getSharedPreferences("qg_prefs", Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadExecutor()

    init {
        if (!prefs.contains(KEY_ENDPOINT)) {
            prefs.edit().putString(KEY_ENDPOINT, DEFAULT_ENDPOINT).apply()
        }
    }

    fun report(status: String, reason: String, weight: Double?, speedSeconds: Int) {
        val endpoint = prefs.getString(KEY_ENDPOINT, DEFAULT_ENDPOINT)?.trim().orEmpty()
        if (endpoint.isBlank()) {
            Log.w(TAG, "Dashboard reporting skipped: endpoint is blank")
            return
        }
        val defects = listOf("no_straw", "deformed", "hole", "expired_date")
            .filter { Regex("\\b${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(reason) }
        val defect = defects.takeIf { it.isNotEmpty() }?.joinToString(",") ?: "none"
        val normalizedStatus = if (status == "PASS") "PASS" else "REJECT"
        val payload = JSONObject()
            .put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date()))
            .put("status", normalizedStatus)
            .put("defect", defect)
            .put("weight", weight ?: JSONObject.NULL)
            .put("speed_sec", speedSeconds)
            .put("tx_command", if (normalizedStatus == "PASS") "SERVO_PASS" else "SERVO_REJECT")
            .toString()
        executor.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = URL(firebaseEndpoint(endpoint)).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.connectTimeout = 8000; conn.readTimeout = 8000; conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val responseCode = conn.responseCode
                if (responseCode !in 200..299) {
                    Log.w(TAG, "Dashboard reporting failed with HTTP $responseCode")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Dashboard reporting failed", e)
            } finally { conn?.disconnect() }
        }
    }

    private fun firebaseEndpoint(endpoint: String): String {
        val trimmed = endpoint.trimEnd('/')
        return if (trimmed.endsWith(".json", ignoreCase = true)) trimmed else "$trimmed/factory_logs.json"
    }

    companion object {
        const val KEY_ENDPOINT = "dashboard_endpoint"
        const val DEFAULT_ENDPOINT = "https://qualiguard-23efd-default-rtdb.firebaseio.com/"
        private const val TAG = "DashboardReporter"
    }
}
