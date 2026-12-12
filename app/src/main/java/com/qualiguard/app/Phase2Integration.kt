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
    private val defaultShotDelays = listOf(2, 9, 12)
    private val handler = Handler(Looper.getMainLooper())
    private var attached: Activity? = null
    private var bridge: Stm32Bridge? = null
    private var lastVerdict = ""
    private var weight: Double? = null
    private var hardwareStartPending = false
    private var polling = false
    private var statusBadge: TextView? = null
    private var rxLine: TextView? = null

    fun attach(activity: Activity) {
        if (attached === activity) return
        attached = activity
        val kiosk = KioskController(activity)
        kiosk.enter()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0) as? ViewGroup ?: return
        if (root.findViewWithTag<View>("qg_phase2_controls") == null) {
            val bar = LinearLayout(activity).apply {
                tag = "qg_phase2_controls"; orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(6, 2, 6, 2); setBackgroundColor(0xE6102030.toInt())
            }
            statusBadge = TextView(activity).apply {
                tag = "qg_stm32_status"
                text = "STM32: Waiting USB..."; setTextColor(Color.YELLOW); textSize = 11f; gravity = Gravity.CENTER
                setPadding(6, 0, 6, 0)
                contentDescription = "STM32 USB status. Tap to scan or request USB permission."
                setOnClickListener { bridge?.scan() }
            }
            rxLine = TextView(activity).apply {
                tag = "qg_stm32_rx"
                text = "RX: —"; setTextColor(Color.WHITE); textSize = 11f; gravity = Gravity.CENTER
                setPadding(4, 0, 4, 0); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }
            bar.addView(statusBadge, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f))
            bar.addView(rxLine, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
            fun button(label: String, action: () -> Unit) = Button(activity).apply {
                text = label; isAllCaps = false; textSize = 11f; minHeight = 36; minWidth = 0
                setPadding(2, 0, 2, 0); setOnClickListener { action() }
                bar.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            fun setDelay(index: Int, seconds: Int) {
                val name = listOf("etDelay1", "etDelay2", "etDelay3")[index]
                activity.findViewById<EditText>(activity.resources.getIdentifier(name, "id", activity.packageName))?.setText(seconds.toString())
            }
            fun setDelays(seconds: Int) = listOf("etDelay1", "etDelay2", "etDelay3").forEach { name ->
                activity.findViewById<EditText>(activity.resources.getIdentifier(name, "id", activity.packageName))?.setText(seconds.toString())
            }
            defaultShotDelays.forEachIndexed { index, seconds ->
                button("S${index + 1} ${seconds}s") { setDelay(index, seconds) }
            }
            button("Custom") {
                val field = EditText(activity).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "Seconds" }
                AlertDialog.Builder(activity).setTitle("Manual capture delay").setView(field)
                    .setPositiveButton("Apply") { _, _ -> field.text.toString().toIntOrNull()?.coerceIn(1, 120)?.let(::setDelays) }
                    .setNegativeButton("Cancel", null).show()
            }
            button("Cloud") {
                Toast.makeText(activity, "Live dashboard endpoint: ${DashboardReporter.DEFAULT_ENDPOINT}", Toast.LENGTH_SHORT).show()
            }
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

    private fun updateStatus(status: String) {
        statusBadge?.apply {
            text = status
            setTextColor(when (status) {
                "STM32: Connected" -> Color.GREEN
                "STM32: Permission Denied" -> Color.RED
                else -> Color.YELLOW
            })
        }
    }

    private val pollVerdict = object : Runnable {
        override fun run() {
            val activity = attached
            if (activity == null || activity.isFinishing) { polling = false; return }
            val result = activity.findViewById<TextView>(activity.resources.getIdentifier("tvFinalVerdict", "id", activity.packageName))?.text?.toString()?.trim().orEmpty()
            val reportVisible = activity.findViewById<View>(activity.resources.getIdentifier("reportCard", "id", activity.packageName))?.visibility == View.VISIBLE
            if (!reportVisible) lastVerdict = ""
            if (reportVisible && result in setOf("PASS", "REJECT", "CARTON NOT DETECTED") && result != lastVerdict) {
                lastVerdict = result
                val status = if (result == "PASS") "PASS" else "REJECT"
                bridge?.sendVerdict(status == "PASS")
                val details = activity.findViewById<TextView>(activity.resources.getIdentifier("tvStructureResult", "id", activity.packageName))?.text?.toString().orEmpty()
                DashboardReporter().report(status, details, weight)
                weight = null
            }
            handler.postDelayed(this, 350)
        }
    }

    fun detach(activity: Activity) {
        if (attached === activity) {
            bridge?.close(); bridge = null; attached = null; lastVerdict = ""; polling = false
            statusBadge = null; rxLine = null
            handler.removeCallbacks(pollVerdict)
        }
    }
}
