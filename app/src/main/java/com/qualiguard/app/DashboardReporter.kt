package com.qualiguard.app

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class DashboardReporter {
    private val executor: ScheduledExecutorService = java.util.concurrent.Executors.newScheduledThreadPool(2)

    fun report(
        status: String,
        reason: String,
        weight: Double?,
        endpoint: String = DEFAULT_ENDPOINT,
        onSubmitted: (String) -> Unit = {},
        onDecision: (Boolean) -> Unit = {}
    ) {
        val defects = listOf("deformed", "no_straw", "hole", "no_carton")
            .filter { Regex("\\b${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(reason) }
            .toMutableList()
        val measuredWeight = weight?.takeIf { it > 0.0 }
        if (measuredWeight != null && measuredWeight < 215.0 && "underweight" !in defects) defects.add("underweight")
        if (measuredWeight != null && measuredWeight > 220.0 && "overweight" !in defects) defects.add("overweight")
        val defect = defects.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "none"
        val weightPass = measuredWeight == null || (measuredWeight >= 215.0 && measuredWeight <= 220.0)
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
            .put("supervisor_confirmed", false)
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
                    executor.shutdown()
                    return@execute
                }
                val recordId = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    .optString("name")
                    .takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("Firebase did not return a pending inspection ID")
                onSubmitted(recordId)
                pollForSupervisorDecision(endpoint, recordId, onDecision)
            } catch (e: Exception) {
                Log.w(TAG, "Dashboard reporting failed", e)
                executor.shutdown()
            } finally { conn?.disconnect() }
        }
    }

    fun updatePendingWeight(
        endpoint: String,
        recordId: String,
        status: String,
        reason: String,
        weight: Double?
    ) {
        val defects = listOf("deformed", "no_straw", "hole", "no_carton")
            .filter { Regex("\\b${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(reason) }
            .toMutableList()
        val measuredWeight = weight?.takeIf { it > 0.0 }
        if (measuredWeight != null && measuredWeight < 215.0) defects.add("underweight")
        if (measuredWeight != null && measuredWeight > 220.0) defects.add("overweight")
        val normalizedStatus = if (
            status == "PASS" && (measuredWeight == null || measuredWeight in 215.0..220.0)
        ) "PASS" else "REJECT"
        val update = JSONObject()
            .put("weight", measuredWeight ?: JSONObject.NULL)
            .put("defect", defects.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "none")
            .put("defects", JSONArray(defects))
            .put("verdict", normalizedStatus)
            .put("status", normalizedStatus)
            .put("weight_status", when {
                measuredWeight == null -> "UNWEIGHED_OR_TOO_LIGHT"
                measuredWeight < 215.0 -> "UNDERWEIGHT"
                measuredWeight > 220.0 -> "OVERWEIGHT"
                else -> "IN_RANGE"
            })
            .put("actuator", if (normalizedStatus == "PASS") "SERVO_PASS" else "SERVO_REJECT")
            .put("tx_command", if (normalizedStatus == "PASS") "SERVO_PASS" else "SERVO_REJECT")
            .toString()
        executor.execute {
            patchRecord(endpoint, recordId, update)
        }
    }

    private fun pollForSupervisorDecision(endpoint: String, recordId: String, onDecision: (Boolean) -> Unit) {
        executor.schedule({
            var conn: HttpURLConnection? = null
            try {
                conn = URL(firebaseRecordEndpoint(endpoint, recordId)).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                val responseCode = conn.responseCode
                if (responseCode !in 200..299) {
                    Log.w(TAG, "Supervisor decision check failed with HTTP $responseCode")
                    pollForSupervisorDecision(endpoint, recordId, onDecision)
                    return@schedule
                }
                val record = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                if (record.optBoolean("supervisor_confirmed", false)) {
                    val actuator = record.optString("actuator", record.optString("tx_command"))
                    if (actuator == "SERVO_PASS" || actuator == "SERVO_REJECT") {
                        onDecision(actuator == "SERVO_PASS")
                        executor.shutdown()
                        return@schedule
                    }
                    Log.w(TAG, "Supervisor confirmation has no valid actuator command")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Supervisor decision check failed", e)
            } finally {
                conn?.disconnect()
            }
            pollForSupervisorDecision(endpoint, recordId, onDecision)
        }, 1500, TimeUnit.MILLISECONDS)
    }

    private fun patchRecord(endpoint: String, recordId: String, payload: String) {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(firebaseRecordEndpoint(endpoint, recordId)).openConnection() as HttpURLConnection
            conn.requestMethod = "PATCH"
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "Pending inspection update failed with HTTP ${conn.responseCode}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Pending inspection update failed", e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun firebaseEndpoint(endpoint: String): String {
        val trimmed = endpoint.trimEnd('/')
        val queryIndex = trimmed.indexOf('?')
        val path = if (queryIndex >= 0) trimmed.substring(0, queryIndex) else trimmed
        val query = if (queryIndex >= 0) trimmed.substring(queryIndex) else ""
        val pendingPath = when {
            path.endsWith("/factory_logs.json", ignoreCase = true) ->
                path.dropLast("/factory_logs.json".length) + "/pending_inspections.json"
            path.endsWith(".json", ignoreCase = true) -> path
            else -> "$path/pending_inspections.json"
        }
        return pendingPath + query
    }

    private fun firebaseRecordEndpoint(endpoint: String, recordId: String): String {
        val pendingUrl = firebaseEndpoint(endpoint)
        val queryIndex = pendingUrl.indexOf('?')
        val path = if (queryIndex >= 0) pendingUrl.substring(0, queryIndex) else pendingUrl
        val query = if (queryIndex >= 0) pendingUrl.substring(queryIndex) else ""
        return "${path.removeSuffix(".json")}/$recordId.json$query"
    }

    companion object {
        const val DEFAULT_ENDPOINT = "https://qualiguard-23efd-default-rtdb.firebaseio.com/pending_inspections.json"
        private const val TAG = "DashboardReporter"
    }
}
