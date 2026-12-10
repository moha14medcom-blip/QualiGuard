package com.qualiguard.app

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.view.View
import android.widget.EditText
import androidx.appcompat.app.AlertDialog

class KioskController(private val activity: Activity) {
    private val dpm = activity.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val admin = ComponentName(activity, QualiGuardDeviceAdminReceiver::class.java)

    fun enter() {
        if (!dpm.isDeviceOwnerApp(activity.packageName)) return
        try {
            dpm.setLockTaskPackages(admin, arrayOf(activity.packageName))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO or DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS)
            }
            activity.startLockTask()
        } catch (_: Exception) { }
    }

    fun promptExit() {
        val pin = EditText(activity).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        AlertDialog.Builder(activity).setTitle("إلغاء القفل / Exit Kiosk").setMessage("PIN (default 1234)")
            .setView(pin).setNegativeButton("Cancel", null).setPositiveButton("Exit") { _, _ ->
                if (pin.text.toString() == "1234") try { activity.stopLockTask() } catch (_: Exception) { }
                else android.widget.Toast.makeText(activity, "Incorrect PIN", android.widget.Toast.LENGTH_SHORT).show()
            }.show()
    }
}
