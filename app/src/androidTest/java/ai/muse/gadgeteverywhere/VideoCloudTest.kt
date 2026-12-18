package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * A video call with the real Muse, only with `-e cloud true` on a paired device. The speech comes from a WAV and the picture
 * goes to a SurfaceView over the app's main screen; Python's entry point is called directly, so a device without a microphone
 * can run this, and no setting is read or written. What is spoken starts with "gadget test". Messages and logs (tag
 * VideoCloudTest) carry class names, counts and seconds only.
 */
@RunWith(AndroidJUnit4::class)
class VideoCloudTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cleanup = mutableListOf<File>()

    @After fun deleteFiles() = cleanup.forEach { it.delete() }

    @Test fun videoCallDecodesFrames() {
        Cloud.optedIn()
        val speech = Cloud.speech("gadget test, hello").also { cleanup += it }
        val call = Cloud.whileConnected { EndWatch("video_call", "VideoCall").use { videoCall(speech, Cloud.screen(), it) } }
        Log.i(TAG, call.toString())
        call.problem()?.let { fail("$it; $call") }
    }

    private fun videoCall(speech: File, screen: Activity, end: EndWatch): VideoCallResult {
        val voice = Python.getInstance().getModule("androidtv.voice")
        assertTrue("Opus does not load here, so there are no video calls", voice.callAttr("video_available").toBoolean())
        val microphone = SpeechOnCue(speech)
        val events = CallEvents { if (it == "ready") microphone.speak() }
        val options = JSONObject().put("full_duplex", false).put("idle_timeout", 60).put("overall_timeout", 150)
        val audio = CallAudio(context, microphone)
        val video = CallVideo(context)
        val output = CountedVideo(video)
        var picture = Picture(screen, video)
        var run: PythonRun? = null
        var firstS: Double? = null
        var backS: Double? = null
        try {
            picture.show()
            assertTrue("the call audio did not start", audio.start())
            run = PythonRun(CALL_LIMIT_S) { voice.callAttr("start_video", audio, output, events, options.toString()).toString() }
            run.until(60) { "ready" in events.steps }
            // Waits for longer than is allowed, so that a late picture is told from none.
            if ("ready" in events.steps && run.until(40) { video.renderedFrames > 0 }) {
                firstS = run.seconds
                run.until(3) { false }
                // As a rotation does it: the surface goes, and a new one comes a moment later.
                picture.hide()
                run.until(1) { false }
                picture = Picture(screen, video)
                val before = video.renderedFrames
                val from = run.seconds
                output.since = UnitCounts()
                picture.show()
                if (run.until(15) { video.renderedFrames > before }) backS = run.seconds - from
            }
        } finally {
            run?.end { voice.callAttr("hang_up").toBoolean() }
            audio.close()
            video.close()
            picture.hide()
        }
        val units = output.units
        val since = output.since ?: UnitCounts()
        return VideoCallResult("ready" in events.steps, events.frames, units.all, units.keyframes, units.complete,
            video.renderedFrames, video.droppedUnits, firstS, backS, since.all, since.keyframes, since.complete,
            video.stopped, run?.ok ?: false, run?.outcome, end.unconfirmed)
    }

    /** One surface of the call's picture, on screen as in the app: a SurfaceView that hands its surface to the video and takes it back. */
    private class Picture(private val screen: Activity, private val video: CallVideo) : SurfaceHolder.Callback {
        private var view: SurfaceView? = null
        @Volatile private var attached = false

        fun show() {
            onMain {
                val shown = SurfaceView(screen).apply { keepScreenOn = true; holder.addCallback(this@Picture) }
                screen.addContentView(shown, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                view = shown
            }
            assertTrue("the screen gave no surface", Cloud.holds(5000) { attached })
        }

        fun hide() {
            onMain { view?.let { (it.parent as ViewGroup).removeView(it) }; view = null }
            if (!Cloud.holds(5000) { !attached }) Log.w(TAG, "the surface is still there")
        }

        override fun surfaceCreated(holder: SurfaceHolder) { video.attach(holder.surface); attached = true }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
        override fun surfaceDestroyed(holder: SurfaceHolder) { video.detach(holder.surface); attached = false }

        private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private companion object {
        const val TAG = "VideoCloudTest"
        /** All waits for the call together. It is hung up after that, whatever happened. */
        const val CALL_LIMIT_S = 120
    }
}

/** What a video call came to. The numbers of units tell what Muse sent apart from what the decoder made of it. */
internal data class VideoCallResult(
    val ready: Boolean,
    /** Units Muse sent, as Python counts them, and units that reached Kotlin. */
    val sent: Int, val received: Int,
    /** Keyframes among them, and those with both SPS and PPS: CallVideo can start only from such a one. */
    val keyframes: Int, val complete: Int,
    val rendered: Int, val dropped: Int,
    /** Seconds from the start of the call to the first picture, and from the second surface to its first picture. */
    val firstS: Double?, val backS: Double?,
    /** Units, keyframes and those with SPS and PPS since just before the second surface was shown. */
    val unitsSince: Int, val keyframesSince: Int, val completeSince: Int,
    val stopped: Boolean, val ok: Boolean, val outcome: String?, val unconfirmed: String?,
) {
    /** The first thing that went wrong, or null. */
    fun problem(): String? = when {
        unconfirmed != null -> EndWatch.UNCONFIRMED
        outcome != null && !ok -> "the call failed"
        !ready -> "the call was never ready"
        sent == 0 && received == 0 -> "Muse sent no video"
        received == 0 -> "Muse sent video and none of it reached the screen's side"
        rendered == 0 && complete == 0 -> "Muse sent video without one keyframe that has SPS and PPS, so nothing was decoded"
        rendered == 0 -> "Muse sent video and the decoder drew nothing"
        firstS == null || firstS > FIRST_S -> "the first picture came too late"
        outcome != null && outcome !in CallEvents.GOOD_ENDS -> "the call ended by itself"
        backS == null && unitsSince == 0 -> "no picture on a new surface: Muse paused the video"
        backS == null && keyframesSince == 0 -> "no picture on a new surface: Muse sent no keyframe for it"
        backS == null && completeSince == 0 -> "no picture on a new surface: no keyframe for it had SPS and PPS"
        backS == null -> "no picture on a new surface: Muse sent a keyframe with SPS and PPS for it and the decoder drew nothing"
        stopped -> "the decoder failed and the video stopped"
        outcome == null -> "the call did not end after the hang-up"
        else -> null
    }

    companion object { const val FIRST_S = 20.0 }
}

/** Counts access units and looks only at the kinds of NAL unit in them. */
internal class UnitCounts {
    @Volatile var all = 0; private set
    @Volatile var keyframes = 0; private set
    /** Keyframes with both SPS and PPS. */
    @Volatile var complete = 0; private set

    fun add(unit: ByteArray) {
        all++
        if (!H264.isKeyframe(unit)) return
        keyframes++
        if (H264.parameterSets(unit) != null) complete++
    }
}

/** The call's video output as Python uses it, counting what comes. */
internal class CountedVideo(private val video: CallVideo) {
    val units = UnitCounts()
    /** Counts too, from when it is set. */
    @Volatile var since: UnitCounts? = null
    fun writeUnit(unit: ByteArray) { units.add(unit); since?.add(unit); video.writeUnit(unit) }
    fun needsKeyframe(): Boolean = video.needsKeyframe()
}
