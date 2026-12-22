package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** The self-test of the report screen, on the device's own hardware, without the service or Muse. */
@RunWith(AndroidJUnit4::class)
class SelfTestDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private lateinit var scenario: ActivityScenario<Activity>
    private lateinit var host: Activity
    private lateinit var test: SelfTest

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun eventually(what: String, millis: Long = 15_000, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + millis
        while (SystemClock.elapsedRealtime() < end) { if (check()) return; Thread.sleep(50) }
        assertTrue("$what within $millis ms", check())
    }
    /** What a callback got, and whether each came on the main thread. */
    private class Answers<T> {
        val all = CopyOnWriteArrayList<Pair<T, Boolean>>()
        val take: (T) -> Unit = { all.add(it to (Looper.myLooper() == Looper.getMainLooper())) }
        val single: T get() = all.single().also { assertTrue("on the main thread", it.second) }.first
    }

    @Before fun start() {
        scenario = ActivityScenario.launch<Activity>(Intent(context, LicensesActivity::class.java))
        scenario.onActivity { host = it }
        test = onMain { SelfTest(host) }
    }
    @After fun end() {
        onMain { test.stopAll() }
        scenario.close()
    }

    @Test fun advertisingAgreesWithTheHealthCheck() {
        val supported = onMain { Doctor.advertisingSupported(host) }
        val chip = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter != null
        val expected = when (supported) { true -> Outcome.OK; false -> if (chip) Outcome.PROBLEM else Outcome.ABSENT; null -> Outcome.SKIPPED }
        assertEquals(StepResult(Step.ADVERTISING, expected), onMain { test.advertising() })
    }

    /** Some devices throw a SecurityException where Android is asked about Bluetooth: the step can't tell, and is skipped. */
    @Test fun advertisingIsSkippedWhereAndroidRefusesToSay() {
        val refused = onMain {
            SelfTest(object : Activity() {
                override fun getApplicationContext(): Context = context.applicationContext
                override fun checkSelfPermission(permission: String): Int = throw SecurityException("as some devices do")
            })
        }
        assertEquals(StepResult(Step.ADVERTISING, Outcome.SKIPPED), onMain { refused.advertising() })
    }

    @Test fun castReturnsOkWithACount() {
        val answers = Answers<StepResult>()
        onMain { test.cast(answers.take) }
        assertTrue("it does not block the main thread", answers.all.isEmpty())
        eventually("the scan") { answers.all.isNotEmpty() }
        assertEquals(Step.CAST, answers.single.step)
        assertEquals(Outcome.OK, answers.single.outcome)
        assertTrue(answers.single.note, answers.single.note.matches(Regex("found \\d+")))
    }

    @Test fun speakAnswersOnceWithWhatWasHeard() {
        val answers = Answers<String>()
        onMain { test.speak(answers.take) }
        assertTrue(onMain { test.busy })
        eventually("an answer", 20_000) { answers.all.isNotEmpty() }
        assertTrue(answers.single, answers.single in listOf("speech", "tone", "none"))
        assertFalse(onMain { test.busy })
        Thread.sleep(1500)
        assertEquals(1, answers.all.size)
    }

    @Test fun aToneStandsInWhereThereIsNoVoice() {
        val engine = NativeMedia.speechEngine
        // It says it has failed before its constructor has even returned, as Android's own can.
        NativeMedia.speechEngine = { c, ready -> TextToSpeech(c) {}.also { ready.onInit(TextToSpeech.ERROR) } }
        try {
            val answers = Answers<String>()
            onMain { test.speak(answers.take) }
            eventually("the tone ends", 5_000) { answers.all.isNotEmpty() }
            assertEquals("tone", answers.single)
            assertFalse(onMain { test.busy })
        } finally { NativeMedia.speechEngine = engine }
    }

    @Test fun leavingStopsEverythingWhileSpeaking() {
        val answers = Answers<String>()
        onMain { test.speak(answers.take) }
        leave()
        Thread.sleep(3000)
        assertTrue("no answer after leaving", answers.all.isEmpty())
    }

    private fun microphoneWorks(): Boolean = Hardware.micAvailable(context) && onMain {
        val mic = MicCapture(context, 16000, MediaRecorder.AudioSource.VOICE_RECOGNITION)
        mic.start().also { mic.stop() }
    }

    @Test fun recordAndPlayWorksOnTheEmulatorMic() {
        assumeTrue("a microphone", microphoneWorks())
        val files = stored()
        val answers = Answers<Boolean>()
        onMain { test.recordAndPlay(1, answers.take) }
        assertTrue(onMain { test.busy })
        assertEquals(16000, onMain { test.recordForTest }!!.sampleRate)
        eventually("it played") { answers.all.isNotEmpty() }
        assertTrue(answers.single)
        assertFalse(onMain { test.busy })
        assertNull(onMain { test.recordForTest })
        assertEquals("nothing is written", files, stored())
    }

    private fun stored(): List<String> = listOf(context.filesDir, context.cacheDir)
        .flatMap { root -> root.walk().filter { it.isFile && (it.extension in listOf("pcm", "wav", "jpg") || it.path.contains("/workspace/")) }.map { it.path }.toList() }.sorted()

    @Test fun ringStopsByItself() {
        onMain { test.ring() }
        assertTrue(onMain { test.busy })
        Thread.sleep(3000)
        assertTrue("it still rings", onMain { test.busy })
        Thread.sleep(3000)
        assertFalse(onMain { test.busy })
    }

    /** A call as the app knows one, with no microphone or engine behind it. */
    private fun duringACall(block: () -> Unit) {
        assertTrue(onMain { CallSession.beginWakeCall(context) })
        try { block() } finally { endCall() }
    }
    private fun endCall() {
        onMain { if (CallSession.isActive()) CallSession.endWakeCall("hung_up", null) }
        eventually("the call ends") { !CallSession.isActive() }
    }

    @Test fun duringACallNothingSoundsOrRecords() {
        assertFalse(onMain { test.callActive })
        duringACall {
            val spoken = Answers<String>()
            val played = Answers<Boolean>()
            onMain {
                assertTrue(test.callActive)
                test.ring()
                assertFalse("no ring", test.busy)
                test.speak(spoken.take)
                assertFalse("no voice", test.busy)
                test.recordAndPlay(1, played.take)
                assertFalse("no recording", test.busy)
                assertNull(test.recordForTest)
            }
            eventually("both answer at once", 1000) { spoken.all.isNotEmpty() && played.all.isNotEmpty() }
            assertEquals("none", spoken.single)
            assertFalse(played.single)
        }
    }

    @Test fun aCallThatBeginsWhileRecordingStopsThePlayback() {
        assumeTrue("a microphone", microphoneWorks())
        val answers = Answers<Boolean>()
        onMain { test.recordAndPlay(1, answers.take) }
        try {
            duringACall {
                eventually("an answer") { answers.all.isNotEmpty() }
                assertFalse("not played into the call", answers.single)
                assertFalse(onMain { test.busy })
            }
        } finally { endCall() }
    }

    /** As the report screen does it: everything stops when it is paused. */
    private fun leave() {
        val app = context.applicationContext as Application
        var took = -1L
        val watch = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPaused(activity: Activity) {
                if (activity !== host) return
                val from = SystemClock.elapsedRealtime()
                test.stopAll()
                assertFalse(test.busy)
                took = SystemClock.elapsedRealtime() - from
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(watch)
        try { scenario.moveToState(Lifecycle.State.STARTED) } finally { app.unregisterActivityLifecycleCallbacks(watch) }
        assertTrue("stopped within 200 ms: $took", took in 0..200)
        assertFalse(onMain { test.busy })
    }

    @Test fun leavingStopsEverythingWhileRecording() {
        assumeTrue("a microphone", microphoneWorks())
        val answers = Answers<Boolean>()
        onMain { test.recordAndPlay(5, answers.take) }
        val record = onMain { test.recordForTest }!!
        Thread.sleep(300)
        assertEquals(AudioRecord.RECORDSTATE_RECORDING, record.recordingState)
        leave()
        assertEquals("released", AudioRecord.STATE_UNINITIALIZED, record.state)
        Thread.sleep(6000)
        assertTrue("no answer after leaving", answers.all.isEmpty())
    }

    @Test fun leavingStopsEverythingWhileRinging() {
        onMain { test.ring() }
        assertTrue(onMain { test.busy })
        leave()
    }

    @Test fun leavingStopsEverythingWhileTheToneStandsIn() {
        val engine = NativeMedia.speechEngine
        NativeMedia.speechEngine = { c, ready -> TextToSpeech(c) {}.also { ready.onInit(TextToSpeech.ERROR) } }
        try {
            val answers = Answers<String>()
            onMain { test.speak(answers.take) }
            Thread.sleep(200)
            assertTrue("the tone sounds", onMain { test.busy })
            leave()
            Thread.sleep(1500)
            assertTrue("no answer after leaving", answers.all.isEmpty())
        } finally { NativeMedia.speechEngine = engine }
    }

    @Test fun afterStopAllNothingStarts() {
        val spoken = Answers<String>()
        val played = Answers<Boolean>()
        val cast = Answers<StepResult>()
        onMain {
            test.speak(spoken.take); test.cast(cast.take)
            test.stopAll(); test.stopAll()
            test.speak(spoken.take); test.recordAndPlay(1, played.take); test.cast(cast.take); test.ring(); test.showCard(); test.openCamera()
            assertEquals(Outcome.SKIPPED, test.advertising().outcome)
            assertFalse(test.busy)
        }
        Thread.sleep(9000)
        assertTrue(spoken.all.isEmpty() && played.all.isEmpty() && cast.all.isEmpty())
        assertEquals("no screen came up", host, GadgetApplication.visibleActivity.get())
    }

    private fun texts(view: View): List<String> =
        if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else listOfNotNull((view as? TextView)?.text?.toString())

    private fun started(activity: Class<out Activity>, start: () -> Unit, check: (Activity) -> Unit) {
        val monitor: Instrumentation.ActivityMonitor = instrumentation.addMonitor(activity.name, null, false)
        try {
            onMain(start)
            val screen = instrumentation.waitForMonitorWithTimeout(monitor, 10_000)
            assertNotNull("${activity.simpleName} starts", screen)
            instrumentation.waitForIdleSync()
            try { check(screen!!) } finally { onMain { screen!!.finish() } }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun theTestCardShowsWithoutTheService() {
        assertNull("no service", DeviceBridge.current)
        started(DisplayActivity::class.java, { test.showCard() }) { screen ->
            Thread.sleep(500)
            assertFalse("it stays", onMain { screen.isFinishing })
            val shown = onMain { texts(screen.window.decorView) }
            assertTrue("$shown", context.getString(R.string.selftest_card_text) in shown)
        }
    }

    @Test fun previewOnlyCameraHasNoCaptureButton() {
        assumeTrue("a camera", Hardware.cameraAvailable(context))
        // The ordinary screen has it: else its absence would say nothing.
        ActivityScenario.launch(CameraActivity::class.java).use { ordinary ->
            ordinary.onActivity { assertNotNull(it.window.decorView.findViewWithTag<View>("camera_capture")) }
        }
        val files = stored()
        started(CameraActivity::class.java, { test.openCamera() }) { screen ->
            assertTrue(screen.intent.getBooleanExtra(CameraActivity.EXTRA_PREVIEW_ONLY, false))
            Thread.sleep(3000)
            val shown = onMain {
                assertNull(screen.window.decorView.findViewWithTag<View>("camera_capture"))
                texts(screen.window.decorView)
            }
            assertFalse("$shown", context.getString(R.string.camera_analyze) in shown || context.getString(R.string.camera_take) in shown)
            assertFalse("$shown", context.getString(R.string.camera_failed) in shown)
        }
        assertEquals("nothing is written", files, stored())
    }
}
