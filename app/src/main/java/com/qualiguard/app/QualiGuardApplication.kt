package com.qualiguard.app

import android.app.Application
import android.app.Activity
import android.os.Bundle

class QualiGuardApplication : Application(), Application.ActivityLifecycleCallbacks {
    override fun onCreate() { super.onCreate(); registerActivityLifecycleCallbacks(this) }
    override fun onActivityResumed(activity: Activity) {
        if (activity is MainActivity) Phase2Integration.attach(activity)
    }
    override fun onActivityCreated(a: Activity, b: Bundle?) {}
    override fun onActivityStarted(a: Activity) {}
    override fun onActivityPaused(a: Activity) {}
    override fun onActivityStopped(a: Activity) {}
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    override fun onActivityDestroyed(a: Activity) { if (a is MainActivity) Phase2Integration.detach(a) }
}
