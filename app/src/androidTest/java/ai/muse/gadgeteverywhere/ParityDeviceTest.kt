package ai.muse.gadgeteverywhere

import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Parity features checked on a real Android runtime. */
@RunWith(AndroidJUnit4::class)
class ParityDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun eventually(timeout: Long = 10000, test: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (test()) return
            Thread.sleep(150)
        }
        assertTrue("condition was not observed within ${timeout}ms", test())
    }

    private fun texts(view: View, into: MutableList<String> = mutableListOf()): List<String> {
        if (view is TextView) into.add(view.text.toString())
        if (view is ViewGroup) for (i in 0 until view.childCount) texts(view.getChildAt(i), into)
        return into
    }

    @Test fun healthCheckRunsWithoutTheService() {
        instrumentation.runOnMainSync { GadgetService.stop(context) }
        instrumentation.runOnMainSync {
            context.startActivity(Intent(context, ProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        eventually { GadgetApplication.visibleActivity.get() is ProbeActivity }
        val activity = GadgetApplication.visibleActivity.get()!!
        eventually {
            var rows = emptyList<String>()
            instrumentation.runOnMainSync { rows = texts(activity.window.decorView) }
            rows.any { it == "Pairing" } && rows.any { it == "Network" }
        }
    }

    @Test fun micDetectionIgnoresAStubBuiltInMic() {
        val builtIn = android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
        assertFalse(Hardware.micAvailable(false, intArrayOf(builtIn)))
        assertFalse(Hardware.micAvailable(false, intArrayOf()))
        assertTrue(Hardware.micAvailable(true, intArrayOf()))
        assertTrue(Hardware.micAvailable(true, intArrayOf(builtIn)))
        val external = mutableListOf(
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE, android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        if (android.os.Build.VERSION.SDK_INT >= 31) external.add(android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
        for (type in external) assertTrue("type $type", Hardware.micAvailable(false, intArrayOf(builtIn, type)))
        // The Context overload delegates to the same rule.
        val declared = context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
        if (declared) assertTrue(Hardware.micAvailable(context))
    }

    /** Opt-in: set `settings put global http_proxy host:port` and pass -e expectProxy http://host:port. */
    @Test fun proxyFollowsTheGlobalSetting() {
        val expected = InstrumentationRegistry.getArguments().getString("expectProxy")
        org.junit.Assume.assumeTrue("needs a global proxy set from the shell", expected != null)
        assertEquals(expected, ProxyEnv.current(context).first)
    }
}
