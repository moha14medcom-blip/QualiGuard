package com.qualiguard.app

import android.app.Activity
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

object Phase2Integration {
    private val handler = Handler(Looper.getMainLooper())
    private var attached: Activity? = null
    private var bridge: Stm32Bridge? = null
    private var lastVerdict = ""
    private var weight: Double? = null
    private var inspectionWeight: Double? = null
    private var reportSent = false
    private var pendingInspectionId: String? = null
    private var inspectionStatus = ""
    private var inspectionDetails = ""
    private var reporter: DashboardReporter? = null
    private var hardwareStartPending = false
    private var polling = false
    private var statusBadge: TextView? = null
    private var rxLine: TextView? = null

    fun attach(activity: Activity) {
        if (attached === activity) return
        attached = activity
        val kiosk = KioskController(activity)
        kiosk.enter()
        activity.findViewById<Button>(activity.resources.getIdentifier("btnStart", "id", activity.packageName))
            ?.visibility = View.VISIBLE
        val root = activity.findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0) as? ViewGroup ?: return
        if (root.findViewWithTag<View>("qg_phase2_controls") == null) {
            val bar = LinearLayout(activity).apply {
                tag = "qg_phase2_controls"; orientation = LinearLayout.VERTICAL
                setPadding(6, 4, 6, 4); setBackgroundColor(0xE6102030.toInt())
            }
            val statusRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            }
            statusBadge = TextView(activity).apply {
                tag = "qg_stm32_status"
                text = "Waiting for STM32..."; setTextColor(Color.YELLOW); textSize = 11f; gravity = Gravity.CENTER
                setPadding(6, 0, 6, 0)
                contentDescription = "STM32 USB status. Tap to scan or request USB permission."
                setOnClickListener { bridge?.scan() }
            }
            rxLine = TextView(activity).apply {
                tag = "qg_stm32_rx"
                text = "RX: —"; setTextColor(Color.WHITE); textSize = 11f; gravity = Gravity.CENTER
                setPadding(4, 0, 4, 0); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }
            statusRow.addView(statusBadge, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f))
            statusRow.addView(rxLine, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
            bar.addView(statusRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            fun button(label: String, action: () -> Unit) = Button(activity).apply {
                text = label; isAllCaps = false; textSize = 11f; minHeight = 36; minWidth = 0
                setPadding(2, 0, 2, 0); setOnClickListener { action() }
                statusRow.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            val delayRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            }
            listOf("etDelay1", "etDelay2", "etDelay3").forEachIndexed { index, name ->
                val input = activity.findViewById<EditText>(
                    activity.resources.getIdentifier(name, "id", activity.packageName)
                ) ?: return@forEachIndexed
                (input.parent as? ViewGroup)?.removeView(input)
                input.apply {
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER
                    isSingleLine = true
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    hint = "T${index + 1}"
                    setPadding(4, 0, 4, 0)
                    minHeight = 36
                    contentDescription = "Shot ${index + 1} delay in seconds (T${index + 1})"
                }
                val label = TextView(activity).apply {
                    setTextColor(Color.WHITE); textSize = 10f; gravity = Gravity.CENTER
                    text = "Shot ${index + 1}: ${input.text}s"
                }
                input.addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        label.text = "Shot ${index + 1}: ${s?.toString().orEmpty()}s"
                    }
                    override fun afterTextChanged(s: android.text.Editable?) = Unit
                })
                val fieldColumn = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                    setPadding(4, 0, 4, 0)
                    addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                delayRow.addView(fieldColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            bar.addView(delayRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            button("Cloud") {
                Toast.makeText(activity, "Live dashboard endpoint: ${DashboardReporter.DEFAULT_ENDPOINT}", Toast.LENGTH_SHORT).show()
            }
            button("Unlock / Settings") { promptSettings(activity) }
            button("Exit") { kiosk.promptExit() }
            val params = if (root is android.widget.RelativeLayout) android.widget.RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                addRule(android.widget.RelativeLayout.ALIGN_PARENT_TOP); topMargin = (8 * activity.resources.displayMetrics.density).toInt()
                leftMargin = (8 * activity.resources.displayMetrics.density).toInt(); rightMargin = leftMargin
            } else ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            root.addView(bar, params)
        } else {
            statusBadge = root.findViewWithTag("qg_stm32_status")
            rxLine = root.findViewWithTag("qg_stm32_rx")
            statusBadge?.setOnClickListener { bridge?.scan() }
            statusBadge?.contentDescription = "STM32 USB status. Tap to scan or request USB permission."
        }
        bridge = Stm32Bridge(
            activity.applicationContext,
            onStart = { receivedWeight ->
                handler.post {
                    if (activity.isFinishing) return@post
                    val startButton = activity.findViewById<Button>(activity.resources.getIdentifier("btnStart", "id", activity.packageName))
                    if (startButton?.isEnabled == true) {
                        weight = receivedWeight?.takeIf { it > 0.0 }
                        hardwareStartPending = true
                        try {
                            startButton.performClick()
                        } finally {
                            hardwareStartPending = false
                        }
                    }
                }
            },
            onStatus = ::updateStatus,
            onLine = { line -> rxLine?.text = "RX: $line" }
        ).also { it.start() }
        if (!polling) { polling = true; handler.post(pollVerdict) }
    }

    /** Called from MainActivity.onResume so an already-attached USB device is rediscovered. */
    fun onResume(activity: Activity) {
        if (attached !== activity) attach(activity) else bridge?.scan()
    }

    fun onStartButtonClicked() {
        if (!hardwareStartPending) weight = null
    }

    fun currentWeight(): Double? = weight?.takeIf { it > 0.0 }

    fun overrideWeight(value: Double, status: String, details: String) {
        weight = value.takeIf { it > 0.0 }
        inspectionWeight = weight
        inspectionStatus = status
        inspectionDetails = details
        val activity = attached ?: return
        val recordId = pendingInspectionId ?: return
        val endpoint = activity.getSharedPreferences("qg_prefs", Activity.MODE_PRIVATE)
            .getString("dashboard_endpoint", null)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: DashboardReporter.DEFAULT_ENDPOINT
        reporter?.updatePendingWeight(endpoint, recordId, status, details, weight)
    }

    private fun updateStatus(status: String) {
        statusBadge?.apply {
            text = when (status) {
                "STM32: Waiting USB..." -> "Waiting for STM32..."
                "STM32: Connected" -> "Connected"
                "STM32: Permission Denied" -> "USB permission denied"
                else -> status.removePrefix("STM32: ")
            }
            setTextColor(when (status) {
                "STM32: Connected" -> Color.GREEN
                "STM32: Permission Denied" -> Color.RED
                else -> Color.YELLOW
            })
        }
    }

    private fun promptSettings(activity: Activity) {
        val pin = EditText(activity).apply {
            hint = activity.getString(R.string.pin)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.unlock_settings)
            .setMessage(R.string.enter_operator_pin)
            .setView(pin)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.unlock) { _, _ ->
                if (pin.text.toString() == "1234") showSettingsMenu(activity)
                else Toast.makeText(activity, R.string.incorrect_pin, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showSettingsMenu(activity: Activity) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.settings)
            .setItems(arrayOf(activity.getString(R.string.change_gemini_api_key))) { _, _ ->
                (activity as? MainActivity)?.showGeminiApiKeyDialog()
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private val pollVerdict = object : Runnable {
        override fun run() {
            val activity = attached
            if (activity == null || activity.isFinishing) { polling = false; return }
            val result = activity.findViewById<TextView>(activity.resources.getIdentifier("tvFinalVerdict", "id", activity.packageName))?.text?.toString()?.trim().orEmpty()
            val reportVisible = activity.findViewById<View>(activity.resources.getIdentifier("reportCard", "id", activity.packageName))?.visibility == View.VISIBLE
            if (!reportVisible) {
                lastVerdict = ""
                reportSent = false
                pendingInspectionId = null
            }
            if (reportVisible && !reportSent && result in setOf("PASS", "REJECT", "CARTON NOT DETECTED")) {
                lastVerdict = result
                val measuredWeight = weight?.takeIf { it > 0.0 }
                val weightInRange = measuredWeight == null ||
                    (measuredWeight >= 215.0 && measuredWeight <= 220.0)
                val status = if (result == "PASS" && weightInRange) "PASS" else "REJECT"
                val details = activity.findViewById<TextView>(activity.resources.getIdentifier("tvStructureResult", "id", activity.packageName))?.text?.toString().orEmpty()
                inspectionStatus = status
                inspectionDetails = details
                inspectionWeight = weight
                reportSent = true
                val endpoint = activity.getSharedPreferences("qg_prefs", Activity.MODE_PRIVATE)
                    .getString("dashboard_endpoint", null)
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: DashboardReporter.DEFAULT_ENDPOINT
                val activeReporter = DashboardReporter()
                reporter = activeReporter
                activeReporter.report(
                    status,
                    details,
                    weight,
                    endpoint,
                    onSubmitted = { id ->
                        handler.post {
                            pendingInspectionId = id
                            activeReporter.updatePendingWeight(
                                endpoint, id, inspectionStatus, inspectionDetails, inspectionWeight
                            )
                        }
                    },
                    onDecision = { passed ->
                        handler.post {
                            if (attached === activity && !activity.isFinishing) bridge?.sendVerdict(passed)
                        }
                    }
                )
                weight = null
            }
            handler.postDelayed(this, 350)
        }
    }

    fun detach(activity: Activity) {
        if (attached === activity) {
            bridge?.close(); bridge = null; attached = null; lastVerdict = ""; polling = false
            pendingInspectionId = null; reportSent = false; reporter = null
            statusBadge = null; rxLine = null
            handler.removeCallbacks(pollVerdict)
        }
    }
}
