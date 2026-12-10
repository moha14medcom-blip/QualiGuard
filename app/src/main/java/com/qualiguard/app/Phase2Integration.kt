package com.qualiguard.app

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

object Phase2Integration {
    private val handler = Handler(Looper.getMainLooper())
    private var attached: Activity? = null
    private var bridge: Stm32Bridge? = null
    private var lastVerdict = ""
    private var weight: Double? = null
    private var polling = false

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
            val badge = TextView(activity).apply {
                text = "STM32"; setTextColor(0xFF80CBC4.toInt()); textSize = 11f; gravity = Gravity.CENTER
                setPadding(6, 0, 6, 0)
            }
            bar.addView(badge, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f))
            fun button(label: String, action: () -> Unit) = Button(activity).apply {
                text = label; isAllCaps = false; textSize = 11f; minHeight = 36; minWidth = 0
                setPadding(2, 0, 2, 0); setOnClickListener { action() }
                bar.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            fun setDelays(seconds: Int) = listOf("etDelay1", "etDelay2", "etDelay3").forEach { name ->
                activity.findViewById<EditText>(activity.resources.getIdentifier(name, "id", activity.packageName))?.setText(seconds.toString())
            }
            listOf(2, 9, 12).forEach { seconds -> button("${seconds}s") { setDelays(seconds) } }
            button("Custom") {
                val field = EditText(activity).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "Seconds" }
                AlertDialog.Builder(activity).setTitle("Manual capture delay").setView(field)
                    .setPositiveButton("Apply") { _, _ -> field.text.toString().toIntOrNull()?.coerceIn(1, 120)?.let(::setDelays) }
                    .setNegativeButton("Cancel", null).show()
            }
            button("Exit") { kiosk.promptExit() }
            val params = if (root is android.widget.RelativeLayout) android.widget.RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                addRule(android.widget.RelativeLayout.ALIGN_PARENT_TOP); topMargin = (8 * activity.resources.displayMetrics.density).toInt()
                leftMargin = (8 * activity.resources.displayMetrics.density).toInt(); rightMargin = leftMargin
            } else ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            root.addView(bar, params)
        }
        bridge = Stm32Bridge(activity.applicationContext) { receivedWeight ->
            weight = receivedWeight
            handler.post {
                if (activity.isFinishing) return@post
                activity.findViewById<View>(activity.resources.getIdentifier("btnStart", "id", activity.packageName))?.performClick()
            }
        }.also { it.start() }
        if (!polling) { polling = true; handler.post(pollVerdict) }
    }

    private val pollVerdict = object : Runnable {
        override fun run() {
            val activity = attached
            if (activity == null || activity.isFinishing) { polling = false; return }
            val result = activity.findViewById<TextView>(activity.resources.getIdentifier("tvFinalVerdict", "id", activity.packageName))?.text?.toString()?.trim().orEmpty()
            if (result in setOf("PASS", "REJECT") && result != lastVerdict) {
                lastVerdict = result
                bridge?.sendVerdict(result == "PASS")
                val details = activity.findViewById<TextView>(activity.resources.getIdentifier("tvStructureResult", "id", activity.packageName))?.text?.toString().orEmpty()
                val delays = listOf("etDelay1", "etDelay2", "etDelay3").mapNotNull { name -> activity.findViewById<EditText>(activity.resources.getIdentifier(name, "id", activity.packageName))?.text?.toString()?.toIntOrNull() }
                DashboardReporter(activity).report(result, details, weight, delays.firstOrNull() ?: 9)
                weight = null
            }
            handler.postDelayed(this, 350)
        }
    }

    fun detach(activity: Activity) {
        if (attached === activity) { bridge?.close(); bridge = null; attached = null; lastVerdict = ""; polling = false }
    }
}
