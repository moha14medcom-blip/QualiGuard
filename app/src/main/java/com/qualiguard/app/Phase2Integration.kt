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

/** Lifecycle add-on keeps the original inspection implementation intact and hooks its existing UI controls. */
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
        if (root.findViewWithTag<View>("qg_phase2_controls") != null) return
        val bar = LinearLayout(activity).apply { tag = "qg_phase2_controls"; orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setBackgroundColor(0xCC102030.toInt()) }
        fun button(label: String, action: () -> Unit) = Button(activity).apply { text = label; isAllCaps = false; setOnClickListener { action() }; bar.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        listOf(2, 9, 12).forEach { seconds -> button("${seconds}s") {
            listOf("etDelay1", "etDelay2", "etDelay3").forEach { name -> (activity.findViewById<EditText>(activity.resources.getIdentifier(name, "id", activity.packageName)))?.setText(seconds.toString()) }
        } }
        button("Custom") {
            val field = EditText(activity).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "Seconds" }
            AlertDialog.Builder(activity).setTitle("Manual capture delay").setView(field).setPositiveButton("Apply") { _, _ ->
                val value = field.text.toString().toIntOrNull()?.coerceIn(1, 120) ?: return@setPositiveButton
                listOf("etDelay1", "etDelay2", "etDelay3").forEach { name -> activity.findViewById<EditText>(activity.resources.getIdentifier(name, "id", activity.packageName))?.setText(value.toString()) }
            }.setNegativeButton("Cancel", null).show()
        }
        button("إلغاء القفل / Exit") { kiosk.promptExit() }
        val lp = if (root is android.widget.RelativeLayout) android.widget.RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { addRule(android.widget.RelativeLayout.ALIGN_PARENT_TOP); topMargin = (220 * activity.resources.displayMetrics.density).toInt() } else ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(bar, lp)

        bridge = Stm32Bridge(activity.applicationContext) { receivedWeight ->
            weight = receivedWeight
            handler.post {
                if (activity.isFinishing) return@post
                setTorch(activity, true)
                activity.findViewById<View>(activity.resources.getIdentifier("btnStart", "id", activity.packageName))?.performClick()
            }
        }.also { it.start() }
        if (!polling) { polling = true; handler.post(pollVerdict) }
    }

    private val pollVerdict = object : Runnable {
        override fun run() {
            val a = attached
            if (a == null || a.isFinishing) { polling = false; return }
            val id = a.resources.getIdentifier("tvFinalVerdict", "id", a.packageName)
            val result = a.findViewById<TextView>(id)?.text?.toString()?.trim().orEmpty()
            if (result in setOf("PASS", "REJECT") && result != lastVerdict) {
                lastVerdict = result
                bridge?.sendVerdict(result == "PASS")
                setTorch(a, false)
                val details = a.findViewById<TextView>(a.resources.getIdentifier("tvStructureResult", "id", a.packageName))?.text?.toString().orEmpty()
                val delays = listOf("etDelay1", "etDelay2", "etDelay3").mapNotNull { name -> a.findViewById<EditText>(a.resources.getIdentifier(name, "id", a.packageName))?.text?.toString()?.toIntOrNull() }
                DashboardReporter(a).report(result, details, weight, delays.firstOrNull() ?: 9)
                weight = null
            }
            handler.postDelayed(this, 350)
        }
    }

    private fun setTorch(activity: Activity, enabled: Boolean) {
        try {
            val field = activity.javaClass.getDeclaredField("camera").apply { isAccessible = true }
            val camera = field.get(activity) ?: return
            val control = camera.javaClass.getMethod("getCameraControl").invoke(camera)
            control.javaClass.getMethod("enableTorch", Boolean::class.javaPrimitiveType).invoke(control, enabled)
        } catch (_: Exception) { }
    }
    fun detach(activity: Activity) { if (attached === activity) { bridge?.close(); bridge = null; attached = null; lastVerdict = ""; polling = false } }
}
