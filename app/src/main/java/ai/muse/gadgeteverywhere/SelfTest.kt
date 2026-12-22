package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import org.json.JSONObject

/**
 * The device's own hardware, one thing at a time, for the report screen. Needs neither the service nor Muse, writes
 * nothing, and a result carries only fixed words. Main thread; every answer comes back there.
 *
 * During a call ([callActive]) [ring] does nothing, [speak] answers "none" and [recordAndPlay] false.
 *
 * [stopAll] is the end: nothing answers after it and every later call does nothing. A screen that goes on testing after
 * it was left makes a new one. What [showCard] and [openCamera] opened stays open.
 */
class SelfTest(private val activity: Activity) {
    private class Speaking(val done: (String) -> Unit) {
        var tts: TextToSpeech? = null
        var tone: ToneGenerator? = null
    }

    private class Recording(val done: (Boolean) -> Unit) {
        var mic: MicCapture? = null
        var reader: Thread? = null
        var track: AudioTrack? = null
        @Volatile var cancelled = false
    }

    private val app = activity.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private var focus: AudioFocusRequest? = null
    private var focused = false
    private var speaking: Speaking? = null
    private var recording: Recording? = null
    private var ringing: RingSound? = null
    private val ringOver = Runnable { endRing() }
    @Volatile private var stopped = false

    /** Something records, plays, speaks or rings. */
    val busy: Boolean get() = speaking != null || recording != null || ringing != null

    /** A call has the microphone and the speaker: nothing here sounds or records then. */
    val callActive: Boolean get() = CallSession.isActive()

    /** Tests only: the open microphone. */
    internal val recordForTest: AudioRecord? get() = recording?.mic?.recordForTest

    /** Skipped where it can't be told now: no permission, Bluetooth off, or Android refuses to say. */
    fun advertising(): StepResult {
        val outcome = if (stopped) Outcome.SKIPPED else when (Doctor.advertisingOrNull(activity)) {
            true -> Outcome.OK
            false -> if ((app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter == null) Outcome.ABSENT else Outcome.PROBLEM
            null -> Outcome.SKIPPED
        }
        return StepResult(Step.ADVERTISING, outcome)
    }

    /** Takes about seven seconds. Only the number of receivers is kept, never what they are called. */
    fun cast(done: (StepResult) -> Unit) {
        if (stopped) return
        Thread({
            val result = try {
                StepResult(Step.CAST, Outcome.OK, "found ${CastDiscovery.discover(app).getJSONArray("devices").length()}")
            } catch (e: Exception) {
                Log.w(TAG, "cast: ${e.javaClass.simpleName}")
                StepResult(Step.CAST, Outcome.PROBLEM)
            }
            handler.post { if (!stopped) done(result) }
        }, "selftest-cast").start()
    }

    /** Says a sentence in the device's language; where no voice can, a tone. [done] gets "speech", "tone" or "none" when it is over. */
    fun speak(done: (with: String) -> Unit) {
        if (stopped) return
        endSpeech()
        if (callActive) { handler.post { if (!stopped) done("none") }; return }
        val run = Speaking(done)
        speaking = run
        hold()
        takeFocus()
        later(run, SPEECH_LIMIT_MS) { tone(run) }   // an engine that never answers
        try {
            // The answer can come before the constructor returns, hence the post.
            run.tts = NativeMedia.speechEngine(app) { status -> handler.post { if (speaking === run) if (status == TextToSpeech.SUCCESS) say(run) else tone(run) } }
        } catch (e: RuntimeException) {
            Log.w(TAG, "speech engine: ${e.javaClass.simpleName}")
            handler.post { tone(run) }
        }
    }

    private fun say(run: Speaking) {
        val tts = run.tts ?: return
        if (callActive) return spoke(run, "none")   // it began while the engine got ready
        val started = try {
            tts.setAudioAttributes(attributes)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String) {}
                override fun onDone(id: String) { handler.post { if (run.tone == null) spoke(run, "speech") } }
                @Deprecated("Deprecated in Android")
                override fun onError(id: String) { handler.post { tone(run) } }
            })
            tts.setLanguage(activity.resources.configuration.locales[0]) >= TextToSpeech.LANG_AVAILABLE &&
                tts.speak(activity.getString(R.string.selftest_sentence), TextToSpeech.QUEUE_FLUSH, null, "selftest") == TextToSpeech.SUCCESS
        } catch (e: RuntimeException) {
            Log.w(TAG, "speech: ${e.javaClass.simpleName}")
            false
        }
        if (!started) tone(run)
    }

    /** In place of the voice. */
    private fun tone(run: Speaking) {
        if (speaking !== run || run.tone != null) return
        handler.removeCallbacksAndMessages(run)
        release(run.tts); run.tts = null
        if (callActive) return spoke(run, "none")
        val tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, ToneGenerator.MAX_VOLUME) } catch (_: RuntimeException) { null }
        run.tone = tone
        if (tone != null && tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, TONE_MS)) later(run, TONE_MS + 200L) { spoke(run, "tone") }
        else spoke(run, "none")
    }

    private fun spoke(run: Speaking, with: String) {
        if (speaking !== run) return
        endSpeech()
        run.done(with)
    }

    private fun release(tts: TextToSpeech?) {
        try { tts?.stop(); tts?.shutdown() } catch (e: RuntimeException) { Log.w(TAG, "speech engine: ${e.javaClass.simpleName}") }
    }

    private fun endSpeech() {
        val run = speaking ?: return
        speaking = null
        handler.removeCallbacksAndMessages(run)
        release(run.tts)
        run.tone?.releaseAside()
        settle()
    }

    /** Records [seconds] of 16 kHz mono PCM16 into memory and plays them back. [done] gets false where that did not work. */
    fun recordAndPlay(seconds: Int = 3, done: (played: Boolean) -> Unit) {
        if (stopped) return
        endRecording()
        if (callActive) { handler.post { if (!stopped) done(false) }; return }
        val run = Recording(done)
        recording = run
        val allowed = Hardware.micAvailable(app) && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!allowed) { handler.post { played(run, false) }; return }
        // Hey Muse lets go of the microphone first.
        WakeWord.pause(WakeWord.SELF_TEST) { free ->
            if (recording === run) if (free) record(run, seconds) else handler.post { played(run, false) }
        }
    }

    private fun record(run: Recording, seconds: Int) {
        val mic = MicCapture(app, RATE, MediaRecorder.AudioSource.VOICE_RECOGNITION)
        if (!mic.start()) { handler.post { played(run, false) }; return }
        run.mic = mic
        run.reader = Thread({
            val pcm = ShortArray(RATE * seconds)
            val frame = ShortArray(RATE / 10)
            var count = 0
            val end = SystemClock.elapsedRealtime() + seconds * 1000L + 2000
            while (!run.cancelled && count < pcm.size && SystemClock.elapsedRealtime() < end) {
                val n = mic.read(frame)
                if (n < 0) break
                val take = minOf(n, pcm.size - count)
                frame.copyInto(pcm, count, 0, take)
                count += take
            }
            handler.post { if (recording === run) play(run, pcm, count) }
        }, "selftest-mic").also { it.start() }
    }

    private fun play(run: Recording, pcm: ShortArray, count: Int) {
        closeMic(run)
        if (count == 0 || callActive) return played(run, false)
        takeFocus()
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(count * 2)
                .build()
            run.track = track
            check(track.write(pcm, 0, count) == count) { "short write" }
            track.play()
        } catch (e: RuntimeException) {
            Log.w(TAG, "playback: ${e.javaClass.simpleName}")
            return played(run, false)
        }
        later(run, count * 1000L / RATE + 300) { played(run, true) }
    }

    private fun played(run: Recording, ok: Boolean) {
        if (recording !== run) return
        endRecording()
        run.done(ok)
    }

    /** The reader is out of [MicCapture.read] before the microphone is released. */
    private fun closeMic(run: Recording) {
        run.cancelled = true
        run.reader?.join(500)
        run.reader = null
        run.mic?.stop()
        run.mic = null
    }

    private fun endRecording() {
        val run = recording ?: return
        closeMic(run)
        recording = null
        handler.removeCallbacksAndMessages(run)
        run.track?.release()
        run.track = null
        settle()
    }

    /** The alarm sound, as an alarm has it. */
    fun ring(seconds: Int = 5) {
        if (stopped) return
        endRing()
        if (callActive) return
        hold()
        ringing = RingSound(app).also { it.start() }
        handler.postDelayed(ringOver, seconds * 1000L)
    }

    private fun endRing() {
        val sound = ringing ?: return
        ringing = null
        handler.removeCallbacks(ringOver)
        sound.stop()
        settle()
    }

    fun showCard() {
        if (stopped) return
        val card = JSONObject().put("title", activity.getString(R.string.app_name)).put("text", activity.getString(R.string.selftest_card_text))
        activity.startActivity(Intent(activity, DisplayActivity::class.java).putExtra("request", card.toString()).putExtra(DisplayActivity.EXTRA_LOCAL, true))
    }

    fun openCamera() {
        if (stopped) return
        activity.startActivity(Intent(activity, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_PREVIEW_ONLY, true))
    }

    fun stopAll() {
        stopped = true
        endSpeech()
        endRecording()
        endRing()
        handler.removeCallbacksAndMessages(null)
    }

    private fun later(token: Any, ms: Long, action: () -> Unit) { handler.postAtTime(action, token, SystemClock.uptimeMillis() + ms) }

    /** Before the first sound: Hey Muse must not hear this device talk to itself. */
    private fun hold() = WakeWord.pause(WakeWord.SELF_TEST)

    private fun takeFocus() {
        focused = true
        if (Build.VERSION.SDK_INT >= 26) {
            val request = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes).setOnAudioFocusChangeListener { }.build().also { focus = it }
            audio.requestAudioFocus(request)
        } else @Suppress("DEPRECATION") audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
    }

    /** Gives back what nothing needs any more. */
    private fun settle() {
        if (focused && speaking == null && recording == null) {
            focused = false
            if (Build.VERSION.SDK_INT >= 26) focus?.let { audio.abandonAudioFocusRequest(it) }
            else @Suppress("DEPRECATION") audio.abandonAudioFocus(null)
        }
        if (!busy) WakeWord.resume(WakeWord.SELF_TEST)
    }

    private companion object {
        const val TAG = "SelfTest"
        const val RATE = 16000
        const val TONE_MS = 800
        const val SPEECH_LIMIT_MS = 10_000L
    }
}
