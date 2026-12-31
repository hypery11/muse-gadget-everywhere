package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.speech.RecognizerIntent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject
import java.io.File

typealias Line = ChatLine

/** The conversation lives here, outside any activity, so a rotation or a recreate mid-send loses nothing. */
object ChatModel {
    private fun Line(mine: Boolean, text: String, pending: Boolean = false, failed: Boolean = false) = ChatLine(mine, text, pending, failed, ++seqCounter)
    private var seqCounter = 0L

    val lines = mutableListOf<Line>()
    var historyNote: String? = null
    var draft = ""
    var image: ByteArray? = null
    var imageNote: String? = null
    var busy = false
    /** A photo is being prepared; Send waits. [photoGen] changes when it is removed, so a late result is dropped. */
    var preparing = false
    private var photoGen = 0
    /** The page currently showing the conversation, if any. */
    var page: ChatPage? = null

    /** Opens the live subscription; device tests replace it so nothing connects to a Muse. */
    @Volatile var subscriber: ChatSubscriber = ChatClient.PythonSubscriber
    /** How long to wait before subscribing again after it ended or couldn't open, while the page is showing. */
    @Volatile var retryMs = 3000L

    private class Live(val owner: Any = Any()) { var subscription: ChatSubscription? = null }
    private var current: Live? = null
    /** The line showing "Muse is answering…" for the send in flight, and the replies already attached to lines. */
    private var waitingLine: Line? = null
    private val bound = object : LinkedHashMap<String, Line>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Line>?) = size > 32
    }
    private val retry = Runnable { startLive() }
    /** The line the last send's result filled in, for a moment: a reply that only now reaches the page is already on it. */
    private var lastFinal: Line? = null
    private var lastFinalAt = 0L
    private const val GRACE_MS = 5000L

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** Opens and closes subscriptions and relays send outcomes to Python, one at a time, off the main thread. */
    private val live = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val app get() = GadgetApplication.app

    fun refresh() { page?.render() }
    fun showImageNote(text: String) { imageNote = text; page?.photoChanged() }

    private var historyRequests = 0
    private var historyApplied = 0
    /** The lines the last history answer made, and when: a live event for one of them just after is the same message. */
    private val fromHistory = mutableListOf<Line>()
    private val consumed = HashSet<Line>()
    private var historyAt = 0L

    private fun inHistoryGrace() = fromHistory.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - historyAt < GRACE_MS

    /**
     * Fetch the history each time the page opens, unless a send is in flight. The answer is merged, not swapped in: lines
     * made after the request (live events, a send) stay after the history, and the history rows they already cover are left
     * out. An answer older than one already applied is dropped.
     */
    fun loadHistory() {
        if (busy) return
        val id = ++historyRequests
        val asked = seqCounter
        ChatClient.history(app) { result ->
            if (id < historyApplied) return@history
            historyApplied = id
            val rows = result.optJSONArray("messages")
            if (result.optBoolean("ok") && rows != null) {
                val fetched = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                    .map { Line(it.optString("role") == "user", it.optString("text")).also { l -> l.raw = l.text; l.historic = true; l.id = it.optString("id").ifEmpty { null } } }.toMutableList()
                val newer = HistoryMerge.newerThan(lines, asked)
                val merged = HistoryMerge.merge(fetched, newer)
                val kept = HashSet<Line>(newer)
                lines.clear(); lines.addAll(merged)
                bound.entries.removeAll { it.value !in kept }
                if (lastFinal !in kept) lastFinal = null
                fromHistory.clear(); fromHistory.addAll(merged.filter { it.historic }); consumed.clear(); historyAt = android.os.SystemClock.elapsedRealtime()
                historyNote = null
            } else historyNote = app.getString(R.string.chat_history_unavailable)
            refresh()
        }
    }

    fun send(message: String, photo: ByteArray?) {
        busy = true
        val mine = Line(true, if (photo != null) app.getString(R.string.chat_with_photo, message) else message).also { it.raw = message }
        lines.add(mine)
        val waiting = Line(false, app.getString(R.string.chat_answering), pending = true)
        lines.add(waiting)
        draft = ""; image = null; imageNote = null; preparing = false; photoGen++
        sendStarted(waiting)
        ChatClient.send(app, message, photo, if (photo != null) "image/jpeg" else null) { result -> answered(waiting, mine, result) }
    }

    /** A recorded voice note: one line in the conversation, then Muse's reply as for a text message. */
    fun sendVoice(wav: ByteArray, seconds: Int) {
        busy = true
        val mine = Line(true, app.getString(R.string.chat_voice_line, seconds))
        lines.add(mine)
        val waiting = Line(false, app.getString(R.string.chat_answering), pending = true)
        lines.add(waiting)
        sendStarted(waiting)
        ChatClient.sendVoice(app, wav) { result -> answered(waiting, mine, result) }
    }

    private fun sendStarted(waiting: Line) {
        waitingLine = waiting
        current?.subscription?.sending()   // set at once: our own message must not come back as one from elsewhere
    }

    private fun answered(waiting: Line, mine: Line, result: JSONObject) {
        busy = false
        // The id the Muse gave the sent message: the history row for it is matched by it.
        mine.ack = ChatClient.acknowledgedId(result)
        waiting.pending = false
        if (waitingLine === waiting) waitingLine = null
        val streamed = bound.containsValue(waiting)
        val ok = result.optBoolean("ok")
        if (ok) {
            // The result's reply is the final text (upstream joins a turn's messages); a reply that streamed in stays when the result carries none.
            val text = ChatClient.replyText(result)
            if (text.isNotBlank() || !streamed) waiting.text = text.ifBlank { app.getString(R.string.chat_no_reply) }
            // A partial result (the wait ran out mid-answer) is not final: the stream keeps filling the line.
            if (text.isNotBlank() && !result.optBoolean("partial")) { waiting.sealed = true; lastFinal = waiting; lastFinalAt = android.os.SystemClock.elapsedRealtime() }
        } else { waiting.failed = true; waiting.text = app.getString(R.string.chat_failed, ErrorText.safe(app, result.optString("error", app.getString(R.string.err_no_detail)))) }
        // On the main thread like sending(), so a quick next send's flag can't be cleared by this one.
        current?.subscription?.sent(if (ok) result.toString() else null)
        refresh()
    }

    /** Subscribe while the page shows; a subscription that ends or can't open is tried again after [retryMs]. */
    fun startLive() {
        main.removeCallbacks(retry)
        if (page == null || current != null) return
        val mine = Live(); current = mine
        val mineListener = object : ChatListener {
            override fun onUser(text: String) { main.post { if (current === mine) userArrived(text) } }
            override fun onReply(messageId: String, text: String, done: Boolean) { main.post { if (current === mine) replyArrived(messageId, text, done) } }
            override fun onEnded(text: String) { main.post { if (current === mine) { dropLive(); scheduleRetry() } } }
        }
        live.execute {
            val sub = try { subscriber.subscribe(mineListener) } catch (_: Throwable) { null }
            main.post {
                if (current !== mine) sub?.let { s -> live.execute { s.close() } }
                else if (sub == null) { current = null; scheduleRetry() }
                else { mine.subscription = sub; if (busy) sub.sending() }
            }
        }
    }

    private fun scheduleRetry() { if (page != null) main.postDelayed(retry, retryMs) }

    private fun dropLive() {
        val sub = current?.subscription
        current = null
        if (sub != null) live.execute { sub.close() }
    }

    /** The page went away: close the subscription and stop retrying. */
    fun stopLive() { main.removeCallbacks(retry); dropLive() }

    private fun userArrived(text: String) {
        if (inHistoryGrace()) {
            val seen = HistoryMerge.matchUser(fromHistory, consumed, text)
            if (seen != null) { consumed.add(seen); return }
        }
        lines.add(Line(true, text).also { it.raw = text }); refresh()
    }

    /** New replies seen just after a send's result, kept off screen until they finish, by id. */
    private val held = LinkedHashMap<String, String>()

    /**
     * A reply, whole so far ([done] when Muse finished it). It goes on the line already showing it; else, while a send is
     * pending, on that send's line (every message of the turn, joined with a blank line in arrival order, as upstream's
     * reply is). Just after a send's result a new id is held back until it is done, because it may be a message the result
     * already delivered: if its whole text is in the final reply it is dropped, else it gets its own line (and so does one
     * that is still unfinished after [GRACE_MS]).
     */
    private fun replyArrived(id: String, text: String, done: Boolean) {
        if (text.isBlank()) return
        val existing = bound[id]
        val waiting = waitingLine
        val final = lastFinal
        if (existing == null && !(waiting != null && waiting.pending)) {
            // The same message the history already shows, by id: that line is the message, whatever the wording.
            val seen = fromHistory.firstOrNull { !it.mine && it.id == id }
            if (seen != null) { attachToHistory(seen, id, text); return }
        }
        val inGrace = final != null && android.os.SystemClock.elapsedRealtime() - lastFinalAt < GRACE_MS
        if (existing == null && !(waiting != null && waiting.pending) && (inGrace || inHistoryGrace() || held.containsKey(id))) {
            if (!held.containsKey(id)) { heldSince[id] = android.os.SystemClock.elapsedRealtime(); main.postDelayed({ releaseHeld(id) }, GRACE_MS) }
            held[id] = text
            if (done) releaseHeld(id)
            return
        }
        val line = existing ?: if (waiting != null && waiting.pending) waiting else Line(false, text).also { lines.add(it) }
        bound[id] = line
        if (!line.sealed) {
            line.parts[id] = text
            line.text = line.parts.values.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
        }
        refresh()
    }

    private val heldSince = HashMap<String, Long>()

    private fun releaseHeld(id: String) {
        val text = held.remove(id) ?: return
        val since = heldSince.remove(id) ?: Long.MAX_VALUE
        val final = lastFinal
        if (bound[id] != null) return
        // A history answer that came after (or just before) this reply already shows it: that line is the message.
        if (fromHistory.isNotEmpty() && (inHistoryGrace() || historyAt >= since)) {
            val seen = HistoryMerge.matchReply(fromHistory, consumed, id, text)
            if (seen != null) { attachToHistory(seen, id, text); return }
        }
        // The final line already shows it: record its id there (the line is sealed, its text stays), so a history row with it is that line.
        if (final != null && final.text.contains(text.trim())) { bound[id] = final; final.parts[id] = text }
        else { bound[id] = Line(false, text).also { it.parts[id] = text; lines.add(it) } }
        refresh()
    }

    /** The live message is a line the history already made: the live text goes on it (older history never beats newer live text), and later events keep updating it. */
    private fun attachToHistory(line: Line, id: String, text: String) {
        consumed.add(line); bound[id] = line
        line.parts[id] = text
        line.text = line.parts.values.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
        refresh()
    }

    fun prepare(uri: Uri) {
        val mine = ++photoGen
        preparing = true; image = null
        showImageNote(app.getString(R.string.chat_preparing))
        worker.execute {
            // Throwable: an Error escaping an executor task would end the process.
            val outcome = try { ImagePrep.forMuse(app, uri).first to null } catch (e: IllegalArgumentException) { null to e.message?.let { m -> ErrorText.safe(app, m) } } catch (_: Throwable) { null to null }
            main.post {
                if (mine != photoGen) return@post   // removed, or another photo was picked since
                preparing = false
                image = outcome.first
                showImageNote(if (outcome.first != null) app.getString(R.string.chat_photo_ready, outcome.first!!.size / 1024)
                             else outcome.second ?: app.getString(R.string.chat_image_failed))
            }
        }
    }

    /** Drops the photo, or the one still being prepared. */
    fun removePhoto() { photoGen++; preparing = false; image = null; imageNote = null; page?.photoChanged() }

    fun reset() { stopLive(); bound.clear(); held.clear(); heldSince.clear(); waitingLine = null; lastFinal = null; lines.clear(); historyNote = null; draft = ""; image = null; imageNote = null; busy = false
        preparing = false; photoGen++; fromHistory.clear(); consumed.clear(); historyApplied = ++historyRequests }
}

/** The Chat page of the control screen. Views are rebuilt per visit; state is in [ChatModel]. */
class ChatPage(private val activity: Activity) {
    private val model = ChatModel
    private var container: LinearLayout? = null
    private var field: EditText? = null
    private var imageLabel: TextView? = null
    private var sendButton: Button? = null
    private var actionHost: LinearLayout? = null
    private var fixedButtons: List<Button> = emptyList()
    private var audio: android.media.AudioManager? = null
    private var shownMic: Boolean? = null
    private var recorder: VoiceNoteRecorder? = null
    private var recordButton: Button? = null
    private var dictateButton: Button? = null
    /** This page opened the speech screen, or is about to. */
    private var dictating = false
    private var timeLabel: TextView? = null
    /** A call going on (in the background on a phone) has the microphone: a voice note or dictation would compete with it. */
    private val callObserver: () -> Unit = { callChanged() }
    private fun callFree() = !CallSession.isActive()
    private fun callChanged() {
        recordButton?.isEnabled = !model.busy && callFree()
        dictateButton?.isEnabled = callFree()
    }
    private val ticker = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            timeLabel?.text = activity.getString(R.string.chat_voice_recording, (r.elapsedMs / 1000).toInt())
            timeLabel?.postDelayed(this, 250)
        }
    }
    private fun micMaybeChanged() { if (Hardware.callMicAvailable(activity) != shownMic) renderActions() }
    private val deviceCallback = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>?) = micMaybeChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>?) = micMaybeChanged()
    }

    companion object {
        const val PICK_IMAGE = 41
        const val DICTATE = 42
        const val REQUEST_MIC = 62

        /** Asks for the microphone; device tests replace these so no system dialog appears. */
        @Volatile var requestMic: (Activity) -> Unit = { it.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQUEST_MIC) }
        @Volatile var micGranted: (Activity) -> Boolean =
            { it.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        @Volatile var recorderFactory: (android.content.Context) -> VoiceNoteRecorder = { VoiceNoteRecorder(it) }
    }

    /** The activity stopped / started again with this page showing. */
    private var paused = false
    fun pauseLive() { if (model.page === this) { paused = true; model.stopLive() } }
    /** Back from the background: subscribe again and fetch what arrived meanwhile. */
    fun resumeLive() { if (model.page === this && paused) { paused = false; model.startLive(); model.loadHistory() } }

    /** Keep what was typed; the views stay (the activity may only be stopped, not destroyed). */
    fun snapshot() { field?.let { model.draft = it.text.toString() } }

    /** Drop the views: another page is shown, or the activity is going away. */
    fun detach() {
        cancelRecording()
        snapshot()
        audio?.unregisterAudioDeviceCallback(deviceCallback); audio = null
        CallSession.unobserve(callObserver)
        actionHost = null
        container = null; field = null; imageLabel = null; sendButton = null; recordButton = null; dictateButton = null; timeLabel = null
        if (model.page === this) { model.page = null; model.stopLive() }
    }

    fun build(content: LinearLayout) {
        content.addView(Ui.twoToneTitle(activity, activity.getString(R.string.nav_chat), "", 28f).apply { Ui.run { accessibilityHeadingCompat() } })
        content.addView(Ui.bodyText(activity, 15f).apply {
            text = activity.getString(R.string.chat_help); setTextColor(activity.getColor(R.color.ink_dim)); setPadding(0, activity.dp(6), 0, activity.dp(12))
        })
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            tag = "chat_list"
            setBackgroundResource(R.drawable.list_focus)
            setPadding(activity.dp(8), activity.dp(4), activity.dp(8), activity.dp(4))
            contentDescription = activity.getString(R.string.chat_messages)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        container = list
        content.addView(list)
        val input = Ui.field(activity, activity.getString(R.string.chat_hint), true).apply { setText(model.draft) }
        field = input
        content.addView(input)
        val send = Ui.primaryButton(activity, activity.getString(R.string.chat_send)).apply { tag = "chat_send"; isEnabled = canSend(); setOnClickListener { submit() } }
        sendButton = send
        val attach = Ui.secondaryButton(activity, activity.getString(R.string.chat_attach)).apply { tag = "chat_attach"; setOnClickListener { pickImage() } }
        val last = Ui.secondaryButton(activity, activity.getString(R.string.chat_last_photo)).apply { tag = "chat_last_photo"; setOnClickListener { useLastCameraPhoto() } }
        val host = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        actionHost = host
        fixedButtons = listOf(send, attach, last)
        content.addView(host)
        imageLabel = Ui.bodyText(activity, 14f).apply { setTextColor(activity.getColor(R.color.ink_dim)); setPadding(0, activity.dp(8), 0, 0) }
        content.addView(imageLabel)
        updateImageLabel()
        renderActions()
        // The call and dictate buttons follow the microphone: plugging a headset in or out rebuilds the row.
        (activity.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager)?.let {
            it.registerAudioDeviceCallback(deviceCallback, android.os.Handler(android.os.Looper.getMainLooper()))
            audio = it
        }
        CallSession.unobserve(callObserver); CallSession.observe(callObserver)
        model.page = this
        render()
        ChatModel.loadHistory()
        ChatModel.startLive()
    }

    /** The button row and, without a microphone, the one-line explanation. D-pad order: text box, Send, Attach, the rest, the list. */
    private fun renderActions() {
        val host = actionHost ?: return
        val input = field ?: return
        val list = container ?: return
        val hadFocus = host.findFocus()?.tag
        shownMic = Hardware.callMicAvailable(activity)
        timeLabel?.removeCallbacks(ticker)
        if (shownMic != true) recorder?.let { it.cancel(); recorder = null; WakeWord.resume(WakeWord.VOICE_NOTE) }   // the microphone left mid-recording
        host.removeAllViews()
        val buttons = fixedButtons.toMutableList()
        if (model.image != null || model.preparing) {
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_remove_photo)).apply { tag = "chat_remove_photo"; setOnClickListener { model.removePhoto() } })
        }
        val mic = shownMic == true
        recordButton = null; dictateButton = null; timeLabel = null
        val recording = mic && recorder != null
        fixedButtons.forEach { it.isEnabled = !recording && (it !== sendButton || canSend()) }   // no second request while recording
        if (mic && recorder != null) {
            // While recording only the recording controls are added: a call or dictation would fight for the microphone.
            buttons.add(Ui.primaryButton(activity, activity.getString(R.string.chat_voice_stop)).apply { tag = "chat_voice_stop"; setOnClickListener { finishRecording(send = true) } })
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_voice_cancel)).apply { tag = "chat_voice_cancel"; setOnClickListener { finishRecording(send = false) } })
        } else if (mic) {
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_call)).apply { tag = "chat_call"; setOnClickListener { activity.startActivity(Intent(activity, CallActivity::class.java)) } })
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_dictate)).apply {
                tag = "chat_dictate"; isEnabled = callFree(); setOnClickListener { dictate() }
            }.also { dictateButton = it })
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_voice_record)).apply {
                tag = "chat_voice"; isEnabled = !model.busy && callFree(); setOnClickListener { startRecording() }
            }.also { recordButton = it })
        }
        buttons.forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        host.addView(Ui.actions(activity, *buttons.toTypedArray()))
        if (mic && recorder != null) host.addView(note("").apply {
            tag = "chat_voice_time"; setPadding(0, activity.dp(8), 0, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            timeLabel = this; ticker.run()
        })
        if (!mic) host.addView(note(activity.getString(R.string.chat_call_needs_mic)).apply { tag = "chat_call_note"; setPadding(0, activity.dp(8), 0, 0) })
        val order = listOf<View>(input) + buttons + list
        order.forEach { it.id = if (it.id == View.NO_ID) View.generateViewId() else it.id }
        order.forEachIndexed { i, view ->
            if (i + 1 < order.size) { view.nextFocusDownId = order[i + 1].id; view.nextFocusForwardId = order[i + 1].id }
        }
        // The button that had focus may be gone (the microphone left); keep focus inside the row.
        // Focus goes back to the button that had it, or to the first fixed button when that one is gone.
        if (hadFocus != null) (buttons.firstOrNull { it.tag == hadFocus } ?: fixedButtons.first()).requestFocus()
    }

    internal fun render() {
        val list = container ?: return
        list.removeAllViews()
        model.historyNote?.let { list.addView(note(it)) }
        if (model.lines.isEmpty() && model.historyNote == null) list.addView(note(activity.getString(R.string.chat_empty)))
        val photoOnly = activity.getString(R.string.chat_photo_only)
        model.lines.forEach { line ->
            val said = line.shownText(photoOnly, activity.getString(R.string.chat_photo_only_shown))
            list.addView(Ui.bodyText(activity, 16f).apply {
                text = if (line.mine) activity.getString(R.string.chat_you, said) else said
                setTextColor(activity.getColor(if (line.failed) R.color.bad else if (line.mine || line.pending) R.color.ink_dim else R.color.ink))
                setPadding(0, activity.dp(6), 0, activity.dp(6))
            })
        }
        sendButton?.isEnabled = canSend() && recorder == null
        recordButton?.isEnabled = !model.busy && callFree()
        updateImageLabel()
    }

    /** Tap to start; the button row changes to Stop and send / Cancel. Needs the microphone permission, and Hey Muse to let go of the microphone. */
    private fun startRecording() {
        if (recorder != null || model.busy || !callFree()) return
        if (!micGrantedNow()) { requestMic(activity); return }
        WakeWord.pause(WakeWord.VOICE_NOTE) { free ->
            if (recorder != null) return@pause   // a second tap
            if (free && !model.busy && callFree() && record()) return@pause
            WakeWord.resume(WakeWord.VOICE_NOTE)
            showImageNote(activity.getString(R.string.chat_voice_mic_failed))
        }
    }
    private fun record(): Boolean {
        val r = recorderFactory(activity)
        r.onLimit = { activity.runOnUiThread { if (recorder === r) finishRecording(send = true) } }
        r.onEnded = { activity.runOnUiThread { if (recorder === r) {
            val kept = r.elapsedMs > 0
            finishRecording(send = kept)
            showImageNote(activity.getString(R.string.chat_voice_mic_stopped))
        } } }
        if (!r.start()) return false
        recorder = r
        renderActions()
        activity.window.decorView.findViewWithTag<View>("chat_voice_stop")?.requestFocus()
        return true
    }
    private fun micGrantedNow() = micGranted(activity)

    /** The permission dialog answered; a grant starts the recording the user asked for. */
    fun onMicPermission(granted: Boolean) {
        if (granted) startRecording() else showImageNote(activity.getString(R.string.chat_voice_permission))
    }

    private fun finishRecording(send: Boolean) {
        val r = recorder ?: return
        recorder = null
        val seconds = ((r.elapsedMs + 500) / 1000).toInt().coerceAtLeast(1)
        val wav = if (send) r.stop() else { r.cancel(); null }
        WakeWord.resume(WakeWord.VOICE_NOTE)
        renderActions()
        recordButton?.requestFocus()
        if (!send) return
        if (wav == null) { showImageNote(activity.getString(R.string.chat_voice_empty)); return }
        if (model.busy) { showImageNote(activity.getString(R.string.chat_voice_busy)); return }
        model.sendVoice(wav, seconds)
        render()
        if (recordButton?.isEnabled != true) container?.requestFocus()   // the record button waits for the reply
    }

    /** Leaving the page or the app ends a recording with nothing sent; the temp file goes. So does one that still waits for the microphone. */
    fun cancelRecording() {
        val r = recorder
        recorder = null
        r?.cancel()
        WakeWord.resume(WakeWord.VOICE_NOTE)
        if (r == null) return
        timeLabel?.removeCallbacks(ticker)
        if (actionHost != null) renderActions()
    }
    private fun note(text: String) = Ui.bodyText(activity, 14f).apply { this.text = text; setTextColor(activity.getColor(R.color.ink_dim)); setPadding(0, 0, 0, activity.dp(8)) }

    /** Not while a reply is awaited or a photo is still being prepared (it would go without it). */
    private fun canSend() = !model.busy && !model.preparing

    /** The photo was picked, finished, failed or removed: its label, the Remove button and Send follow. */
    internal fun photoChanged() { if (actionHost != null) renderActions(); render() }

    private fun submit() {
        if (model.busy || model.preparing || recorder != null) return
        snapshot()
        val text = model.draft.trim()
        val photo = model.image
        if (text.isEmpty() && photo == null) { field?.error = activity.getString(R.string.message_required); field?.requestFocus(); return }
        val message = text.ifEmpty { GadgetApplication.app.getString(R.string.chat_photo_only) }
        field?.setText("")
        ChatModel.send(message, photo)
        render()
    }

    private fun pickImage() {
        val intents = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= 33) intents.add(Intent(MediaStore.ACTION_PICK_IMAGES))
        intents.add(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE))
        for (intent in intents) {
            try { activity.startActivityForResult(intent, PICK_IMAGE); return } catch (_: ActivityNotFoundException) { }
        }
        showImageNote(activity.getString(R.string.chat_no_picker))
    }

    private fun useLastCameraPhoto() {
        val newest = try {
            DeviceBridge.workspaceFile(activity, "camera").listFiles { f -> f.isFile && f.extension.lowercase() in setOf("jpg", "jpeg", "png") }
                ?.maxByOrNull(File::lastModified)
        } catch (_: Exception) { null }
        if (newest == null) showImageNote(activity.getString(R.string.chat_no_camera_photo)) else ChatModel.prepare(Uri.fromFile(newest))
    }

    private fun dictate() {
        if (!callFree() || dictating) return
        dictating = true
        WakeWord.pause(WakeWord.DICTATION) { free ->
            if (paused || container == null) { endDictation(); return@pause }   // the page was left meanwhile
            if (!free) { endDictation(); showImageNote(activity.getString(R.string.chat_voice_mic_failed)); return@pause }
            try {
                activity.startActivityForResult(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM), DICTATE)
            } catch (_: Exception) { endDictation(); showImageNote(activity.getString(R.string.voice_unavailable)) }
        }
    }

    private fun endDictation() { dictating = false; WakeWord.resume(WakeWord.DICTATION) }

    /** The activity is gone for good, so no result will come. After a rotation the new one gets it. */
    fun destroyed() { if (dictating) endDictation() }

    fun onResult(request: Int, resultCode: Int, data: Intent?) {
        if (request == DICTATE) endDictation()   // whatever the result, the speech screen is done with the microphone
        if (resultCode != Activity.RESULT_OK) return
        when (request) {
            PICK_IMAGE -> data?.data?.let { ChatModel.prepare(it) }
            DICTATE -> {
                val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
                val box = field
                if (spoken.isNotBlank() && box != null) { box.setText((box.text.toString() + " " + spoken).trim()); box.setSelection(box.text.length) }
            }
        }
    }

    private fun showImageNote(text: String) = ChatModel.showImageNote(text)
    internal fun updateImageLabel() {
        imageLabel?.let { it.text = model.imageNote.orEmpty(); it.visibility = if (model.imageNote.isNullOrEmpty()) View.GONE else View.VISIBLE }
    }
}
