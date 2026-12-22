package com.the412banner.bfe.unpack

import android.app.Activity
import android.app.Application
import android.os.Bundle

/** Whether one of BFE's screens is showing. */
object AppFront {
    private var started = 0
    val visible: Boolean get() = started > 0
    /** Called when [visible] changes, on the main thread. */
    @Volatile var onChange: ((Boolean) -> Unit)? = null

    fun install(app: Application) = app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) { if (++started == 1) onChange?.invoke(true) }
        override fun onActivityStopped(activity: Activity) { if (--started == 0) onChange?.invoke(false) }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, out: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    })
}
