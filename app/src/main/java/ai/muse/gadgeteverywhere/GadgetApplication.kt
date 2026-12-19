package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference

class GadgetApplication : Application(), Application.ActivityLifecycleCallbacks {
    companion object {
        @Volatile var visibleActivity = WeakReference<Activity>(null)
        /** Set in onCreate, which runs before any activity, service or receiver of the process. */
        lateinit var app: Application
            private set
    }
    override fun onCreate() {
        super.onCreate()
        app = this
        registerActivityLifecycleCallbacks(this)
        VoiceNoteRecorder.sweep(this)
        BluetoothName.giveBack()   // setup may have been open when the app last ended
    }
    override fun onActivityResumed(activity: Activity) {
        visibleActivity = WeakReference(activity)
        WakeWord.screenResumed(activity)
        BluetoothName.giveBack()   // without the permission it could not go back before
    }
    override fun onActivityPaused(activity: Activity) {
        if (visibleActivity.get() === activity) visibleActivity.clear()
        WakeWord.screenPaused(activity)
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
