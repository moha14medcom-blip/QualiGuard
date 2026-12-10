package com.qualiguard.app

import android.content.Context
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
    fun report(status: String, reason: String, weight: Double?, speedSeconds: Int) {
        val endpoint = prefs.getString("dashboard_endpoint", "")?.trim().orEmpty()
        if (endpoint.isBlank()) return
        val payload = JSONObject().put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date()))
            .put("status", status).put("reason", reason).put("details", reason)
            .put("weight", weight ?: JSONObject.NULL).put("speedSeconds", speedSeconds).toString()
        executor.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = URL(endpoint).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.connectTimeout = 8000; conn.readTimeout = 8000; conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
            } catch (_: Exception) { } finally { conn?.disconnect() }
        }
    }
}
