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
            rows.any { it == "Pairing" } && rows.any { it.startsWith("Network") }
        }
    }

    @Test fun micDetectionIgnoresAStubBuiltInMic() {
        val declared = context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
        val available = Hardware.micAvailable(context)
        val audio = context.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        val external = audio.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).any {
            it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE || it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        assertTrue("available=$available declared=$declared external=$external", available == declared || external)
        if (Hardware.isTv(context) && !declared && !external) assertFalse(available)
    }
}
