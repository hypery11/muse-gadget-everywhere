package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject

/** User-initiated speech input, with explicit local processing and send actions. */
class VoiceActivity : Activity(), RecognitionListener {
    private var recognizer: SpeechRecognizer? = null
    private lateinit var transcript: EditText
    private lateinit var status: TextView
    private lateinit var offline: CheckBox
    /** What [status] says before anything is pressed. */
    private lateinit var ready: String
    private var listening = false
    /** Listen was pressed while a call was still ending, and goes on by itself once that is over. */
    private var waiting = false
    /** After that, or at once without a call: Hey Muse is letting go of the microphone. */
    private var starting = false
    private val callChanged: () -> Unit = { if (!callEnding()) { awaitCallEnd(false); startListening() } }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val (scroll, content) = Ui.screenFrame(this)
        content.addView(Ui.twoToneTitle(this, getString(R.string.voice_title), "", 28f))
        content.addView(Ui.bodyText(this).apply { text = getString(R.string.voice_help) })
        val localAvailable = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        offline = CheckBox(this).apply {
            text = getString(R.string.voice_offline)
            setTextColor(getColor(R.color.ink))
            isChecked = localAvailable
            isEnabled = localAvailable
        }
        content.addView(offline)
        ready = getString(if (localAvailable) R.string.voice_local_ready else R.string.voice_engine_online)
        status = Ui.bodyText(this).apply { text = ready }
        content.addView(status)
        transcript = EditText(this).apply {
            hint = getString(R.string.voice_transcript)
            setTextColor(getColor(R.color.ink))
            setHintTextColor(getColor(R.color.ink_dim))
        }
        content.addView(transcript)
        val listen = Ui.primaryButton(this, getString(R.string.voice_listen)).apply { setOnClickListener { startListening() } }
        content.addView(listen)
        content.addView(Ui.secondaryButton(this, getString(R.string.voice_stop)).apply { setOnClickListener { if (waiting || starting) giveUpStart() else recognizer?.stopListening() } })
        content.addView(Ui.primaryButton(this, getString(R.string.voice_send)).apply {
            setOnClickListener {
                val text = transcript.text.toString().trim()
                if (text.isNotEmpty()) {
                    giveUpStart()
                    isEnabled = false
                    status.setText(R.string.chat_answering)
                    DeviceBridge.current?.emit("voice.text", JSONObject().put("text", forScenes(text)))
                    ChatClient.send(this@VoiceActivity, text, null, null) { result ->
                        isEnabled = true
                        if (isDestroyed) return@send
                        status.text = if (result.optBoolean("ok")) ChatClient.replyText(result).ifBlank { getString(R.string.chat_no_reply) }
                                      else getString(R.string.chat_failed, ErrorText.safe(this@VoiceActivity, result.optString("error", getString(R.string.err_no_detail))))
                    }
                }
            }
        })
        content.addView(Ui.secondaryButton(this, getString(R.string.voice_local_action)).apply {
            setOnClickListener {
                giveUpStart()
                val text = transcript.text.toString().trim().lowercase()
                val action = mapOf("pause" to "pause", "暫停" to "pause", "resume" to "resume", "繼續" to "resume", "stop" to "stop", "停止" to "stop")[text]
                if (action != null) LocalClient.execute(this@VoiceActivity, "media.control", JSONObject().put("action", action)) { status.text = it.toString(2) }
                else if (text.startsWith("scene ") || text.startsWith("場景 ")) {
                    LocalClient.execute(this@VoiceActivity, "automation.run", JSONObject().put("id", text.substringAfter(' '))) { status.text = it.toString(2) }
                } else status.setText(R.string.voice_local_commands)
            }
        })
        setContentView(scroll)
        listen.requestFocus()   // with a remote; the text field above it is for corrections
    }
    private fun startListening() {
        if (listening || busyWithCall()) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!Hardware.recognizerAvailable(this)) { status.setText(R.string.voice_unavailable); return }
        starting = true
        WakeWord.pause(WakeWord.SPEECH_SCREEN) { free ->
            starting = false
            if (listening) return@pause
            // One may have begun while the microphone was being freed.
            if (busyWithCall()) Unit else if (free) recognize() else status.setText(R.string.chat_voice_mic_failed)
            if (!listening) WakeWord.resume(WakeWord.SPEECH_SCREEN)
        }
    }
    /** A call has the microphone, and Android would take it away from the call. One that is only ending is waited for. */
    private fun busyWithCall(): Boolean {
        val ending = callEnding()
        awaitCallEnd(ending)
        if (!ending && !CallSession.isActive()) return false
        status.setText(if (ending) R.string.voice_call_ending else R.string.voice_in_call)
        return true
    }
    /** Hung up, but the engine is not done with it. */
    private fun callEnding() = CallSession.isActive() && !CallSession.isLive()
    private fun awaitCallEnd(wait: Boolean) {
        if (wait == waiting) return
        waiting = wait
        if (wait) CallSession.observe(callChanged) else CallSession.unobserve(callChanged)
    }
    /** Listen was pressed and the microphone is not open yet: once the user did something else it must not open by itself, nor the line promise it. */
    private fun giveUpStart() {
        if (!waiting && !starting) return
        awaitCallEnd(false)
        starting = false
        WakeWord.resume(WakeWord.SPEECH_SCREEN)   // and what waits for the microphone is dropped
        if (status.text.toString() == getString(R.string.voice_call_ending)) status.text = ready
    }
    private fun recognize() {
        try {
            recognizer?.destroy()
            recognizer = if (offline.isChecked && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                         else SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(this)
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offline.isChecked))
            listening = true
            status.setText(R.string.voice_recording)
        } catch (_: Exception) { status.setText(R.string.voice_unavailable) }
    }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 1 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startListening()
        else status.setText(R.string.voice_permission)
    }
    /** The recognizer is done with the microphone. */
    private fun ended() { listening = false; WakeWord.resume(WakeWord.SPEECH_SCREEN) }
    override fun onResults(results: Bundle) {
        ended()
        transcript.setText(results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
        status.setText(R.string.voice_review)
    }
    override fun onPartialResults(results: Bundle) { transcript.setText(results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()) }
    override fun onError(error: Int) { ended(); status.text = getString(R.string.voice_error, error) }
    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rms: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(type: Int, params: Bundle?) {}
    override fun onPause() { giveUpStart(); super.onPause() }
    /** Gives up again, because a press can still arrive between the two. */
    override fun onStop() { giveUpStart(); recognizer?.cancel(); ended(); super.onStop() }
    override fun onDestroy() { recognizer?.destroy(); super.onDestroy() }

    /** Scenes can answer a sent message at once, before Muse does. An event carries at most 8 KiB, and here up to 6 bytes a character. */
    private fun forScenes(text: String) = text.take(1000).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
}
