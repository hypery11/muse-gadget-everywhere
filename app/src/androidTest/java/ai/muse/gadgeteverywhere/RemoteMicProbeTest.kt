package ai.muse.gadgeteverywhere

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.KeyEvent
import android.view.Window
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.log10

/**
 * Remote-microphone probe for a TV with a voice remote. Opt-in: -e remoteMic true.
 *
 * It only observes, while a person holds the remote's microphone button: which keys reach the
 * app, which audio inputs come and go, how loud AudioRecord's input is, and what the system
 * speech recognizer hears. Results go to logcat under the tag RemoteMicProbe. The answer decides
 * whether "hold the remote to talk" can be built (see the 0.5.0-beta.2 design).
 *
 * Arguments: seconds (listening time), consumeSearch=true (keep the voice key from opening the
 * system assistant), lang (speech recognizer language, default zh-TW).
 */
@RunWith(AndroidJUnit4::class)
class RemoteMicProbeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val start = SystemClock.elapsedRealtime()

    private fun log(line: String) {
        Log.i(TAG, "%6d ms  %s".format(SystemClock.elapsedRealtime() - start, line))
    }

    private fun enabled() =
        assumeTrue("the remote microphone probe is opt-in (-e remoteMic true)", args.getString("remoteMic") == "true")

    private fun seconds(default: Int) = args.getString("seconds")?.toIntOrNull()?.coerceIn(5, 120) ?: default

    private fun describe(d: AudioDeviceInfo) = "id=${d.id} type=${d.type} name=${d.productName}"

    /** Opens the app's main screen and logs every key and focus change it sees; consumes voice keys when asked. */
    private fun foreground(consume: Boolean): ActivityScenario<ControlActivity> {
        val scenario = ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java))
        scenario.onActivity { a ->
            val original = a.window.callback
            a.window.callback = object : Window.Callback by original {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    val voiceKey = event.keyCode in VOICE_KEYS
                    val action = if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"
                    log("key ${KeyEvent.keyCodeToString(event.keyCode)} $action repeat=${event.repeatCount} " +
                        "device=${event.device?.name}${if (voiceKey && consume) " (consumed)" else ""}")
                    return if (voiceKey && consume) true else original.dispatchKeyEvent(event)
                }

                override fun onWindowFocusChanged(hasFocus: Boolean) {
                    log("window focus $hasFocus")
                    original.onWindowFocusChanged(hasFocus)
                }
            }
        }
        return scenario
    }

    @Test fun remoteMicRawCapture() {
        enabled()
        val consume = args.getString("consumeSearch") == "true"
        assertEquals("grant RECORD_AUDIO first", PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        val audio = context.getSystemService(AudioManager::class.java)
        log("feature microphone=${context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)} consumeSearch=$consume")
        audio.getDevices(AudioManager.GET_DEVICES_INPUTS).forEach { log("input ${describe(it)}") }
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
                added.filter { it.isSource }.forEach { log("input added ${describe(it)}") }
            }

            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
                removed.filter { it.isSource }.forEach { log("input removed ${describe(it)}") }
            }
        }
        audio.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        val scenario = foreground(consume)
        val rate = 16000
        val chunk = rate / 2
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, chunk * 4))
        try {
            assertEquals("AudioRecord did not initialize", AudioRecord.STATE_INITIALIZED, record.state)
            record.startRecording()
            log("recording state=${record.recordingState} routed=${record.routedDevice?.let { describe(it) }}")
            log(">>> hold the remote's microphone button now and speak for a few seconds")
            val buffer = ShortArray(chunk)
            var loudest = SILENCE
            val end = SystemClock.elapsedRealtime() + seconds(25) * 1000L
            while (SystemClock.elapsedRealtime() < end) {
                val n = record.read(buffer, 0, chunk)
                if (n <= 0) {
                    log("read returned $n")
                    SystemClock.sleep(500)
                    continue
                }
                var sum = 0.0
                var peak = 0
                for (i in 0 until n) {
                    val s = buffer[i].toInt()
                    sum += s.toDouble() * s
                    if (abs(s) > peak) peak = abs(s)
                }
                val db = if (sum == 0.0) SILENCE else 10 * log10(sum / n / (32768.0 * 32768.0))
                if (db > loudest) loudest = db
                val silenced = if (Build.VERSION.SDK_INT >= 29) audio.activeRecordingConfigurations.any { it.isClientSilenced } else null
                log("level %.1f dBFS peak %d routed=%s silenced=%s".format(db, peak, record.routedDevice?.type, silenced))
            }
            log("loudest %.1f dBFS".format(loudest))
        } finally {
            record.release()
            audio.unregisterAudioDeviceCallback(callback)
            scenario.close()
        }
    }

    @Test fun remoteMicSpeechRecognizer() {
        enabled()
        log("recognizer available=${SpeechRecognizer.isRecognitionAvailable(context)}")
        val scenario = foreground(consume = false)
        val done = CountDownLatch(1)
        val main = Handler(Looper.getMainLooper())
        var recognizer: SpeechRecognizer? = null
        main.post {
            recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(object : RecognitionListener {
                    private var loudest = -100f

                    override fun onReadyForSpeech(params: Bundle?) = log("ready for speech")
                    override fun onBeginningOfSpeech() = log("speech began")
                    override fun onRmsChanged(rmsdB: Float) {
                        if (rmsdB > loudest + 2) {
                            loudest = rmsdB
                            log("rms %.1f".format(rmsdB))
                        }
                    }
                    override fun onBufferReceived(buffer: ByteArray?) = log("buffer ${buffer?.size}")
                    override fun onEndOfSpeech() = log("speech ended")
                    override fun onError(error: Int) {
                        log("error $error")
                        done.countDown()
                    }
                    override fun onResults(results: Bundle?) {
                        // Lengths only: what was said never reaches the log.
                        log("results ${results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.map { it.length }}")
                        done.countDown()
                    }
                    override fun onPartialResults(partialResults: Bundle?) =
                        log("partial ${partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.map { it.length }}")
                    override fun onEvent(eventType: Int, params: Bundle?) = log("event $eventType")
                })
                startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, args.getString("lang") ?: "zh-TW")
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName))
            }
            log(">>> speak now, holding the microphone button if nothing is heard")
        }
        try {
            log("finished=${done.await(seconds(20).toLong(), TimeUnit.SECONDS)}")
        } finally {
            main.post { recognizer?.destroy() }
            instrumentation.waitForIdleSync()
            scenario.close()
        }
    }

    private companion object {
        const val TAG = "RemoteMicProbe"
        const val SILENCE = -200.0
        val VOICE_KEYS = setOf(KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_ASSIST, KeyEvent.KEYCODE_VOICE_ASSIST)
    }
}
