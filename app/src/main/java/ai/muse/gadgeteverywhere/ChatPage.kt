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
import java.io.File
import java.util.concurrent.Executors

/** The Chat page of the control screen. The conversation outlives the views, which are rebuilt per visit. */
class ChatPage(private val activity: Activity) {
    private class Line(val mine: Boolean, var text: String, var pending: Boolean = false, var failed: Boolean = false)

    private val lines = mutableListOf<Line>()
    private val worker = Executors.newSingleThreadExecutor()
    private var historyLoaded = false
    private var historyNote: String? = null
    private var draft = ""
    private var image: ByteArray? = null
    private var imageNote: String? = null
    private var busy = false
    private var container: LinearLayout? = null
    private var field: EditText? = null
    private var imageLabel: TextView? = null
    private var sendButton: Button? = null

    companion object {
        const val PICK_IMAGE = 41
        const val DICTATE = 42
    }

    fun detach() { field?.let { draft = it.text.toString() }; container = null; field = null; imageLabel = null; sendButton = null }

    fun build(content: LinearLayout) {
        content.addView(Ui.twoToneTitle(activity, activity.getString(R.string.nav_chat), "", 28f).apply { Ui.run { accessibilityHeadingCompat() } })
        content.addView(Ui.bodyText(activity, 15f).apply {
            text = activity.getString(R.string.chat_help); setTextColor(activity.getColor(R.color.ink_dim)); setPadding(0, activity.dp(6), 0, activity.dp(12))
        })
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            contentDescription = activity.getString(R.string.chat_messages)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        container = list
        content.addView(list)
        val input = Ui.field(activity, activity.getString(R.string.chat_hint), true).apply { setText(draft) }
        field = input
        content.addView(input)
        val send = Ui.primaryButton(activity, activity.getString(R.string.chat_send)).apply { tag = "chat_send"; isEnabled = !busy; setOnClickListener { submit() } }
        sendButton = send
        val attach = Ui.secondaryButton(activity, activity.getString(R.string.chat_attach)).apply { tag = "chat_attach"; setOnClickListener { pickImage() } }
        val last = Ui.secondaryButton(activity, activity.getString(R.string.chat_last_photo)).apply { tag = "chat_last_photo"; setOnClickListener { useLastCameraPhoto() } }
        val buttons = mutableListOf<Button>(send, attach, last)
        if (Hardware.micAvailable(activity)) {
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_dictate)).apply { tag = "chat_dictate"; setOnClickListener { dictate() } })
        }
        content.addView(Ui.actions(activity, *buttons.toTypedArray()))
        imageLabel = Ui.bodyText(activity, 14f).apply { setTextColor(activity.getColor(R.color.ink_dim)); setPadding(0, activity.dp(8), 0, 0) }
        content.addView(imageLabel)
        updateImageLabel()
        // D-pad order: the text box, Send, Attach, then the rest, ending on the message list.
        val order = listOf<View>(input) + buttons.take(1) + buttons.drop(1) + list
        order.forEach { it.id = if (it.id == View.NO_ID) View.generateViewId() else it.id }
        order.forEachIndexed { i, view ->
            if (i + 1 < order.size) { view.nextFocusDownId = order[i + 1].id; view.nextFocusForwardId = order[i + 1].id }
        }
        render()
        if (!historyLoaded) loadHistory()
    }

    private fun render() {
        val list = container ?: return
        list.removeAllViews()
        historyNote?.let { list.addView(note(it)) }
        if (lines.isEmpty() && historyNote == null) list.addView(note(activity.getString(R.string.chat_empty)))
        lines.forEach { line ->
            list.addView(Ui.bodyText(activity, 16f).apply {
                text = if (line.mine) activity.getString(R.string.chat_you, line.text) else line.text
                setTextColor(activity.getColor(if (line.failed) R.color.bad else if (line.mine || line.pending) R.color.ink_dim else R.color.ink))
                setPadding(0, activity.dp(6), 0, activity.dp(6))
            })
        }
    }
    private fun note(text: String) = Ui.bodyText(activity, 14f).apply { this.text = text; setTextColor(activity.getColor(R.color.ink_dim)); setPadding(0, 0, 0, activity.dp(8)) }

    private fun loadHistory() {
        historyLoaded = true
        ChatClient.history(activity) { result ->
            if (activity.isDestroyed) return@history
            val rows = result.optJSONArray("messages")
            if (result.optBoolean("ok") && rows != null) {
                val loaded = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.map {
                    Line(it.optString("role") == "user", it.optString("text"))
                }
                lines.addAll(0, loaded)
                historyNote = null
            } else {
                historyLoaded = false
                historyNote = activity.getString(R.string.chat_history_unavailable)
            }
            render()
        }
    }

    private fun submit() {
        if (busy) return
        val text = field?.text?.toString()?.trim().orEmpty()
        val photo = image
        if (text.isEmpty() && photo == null) { field?.error = activity.getString(R.string.message_required); field?.requestFocus(); return }
        val message = text.ifEmpty { activity.getString(R.string.chat_photo_only) }
        busy = true; sendButton?.isEnabled = false
        lines.add(Line(true, if (photo != null) activity.getString(R.string.chat_with_photo, message) else message))
        val waiting = Line(false, activity.getString(R.string.chat_answering), pending = true)
        lines.add(waiting)
        field?.setText(""); draft = ""; image = null; imageNote = null; updateImageLabel()
        render()
        ChatClient.send(activity, message, photo, if (photo != null) "image/jpeg" else null) { result ->
            busy = false; sendButton?.isEnabled = true
            waiting.pending = false
            if (result.optBoolean("ok")) waiting.text = result.optString("reply").ifBlank { activity.getString(R.string.chat_no_reply) }
            else { waiting.failed = true; waiting.text = activity.getString(R.string.chat_failed, result.optString("error", activity.getString(R.string.err_no_detail))) }
            render()
        }
    }

    private fun pickImage() {
        val intents = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= 33) intents.add(Intent(MediaStore.ACTION_PICK_IMAGES))
        intents.add(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE))
        for (intent in intents) {
            try { activity.startActivityForResult(intent, PICK_IMAGE); return } catch (_: ActivityNotFoundException) { }
        }
        setImageNote(activity.getString(R.string.chat_no_picker))
    }

    private fun useLastCameraPhoto() {
        val newest = try {
            DeviceBridge.workspaceFile(activity, "camera").listFiles { f -> f.isFile && f.extension.lowercase() in setOf("jpg", "jpeg", "png") }
                ?.maxByOrNull(File::lastModified)
        } catch (_: Exception) { null }
        if (newest == null) setImageNote(activity.getString(R.string.chat_no_camera_photo)) else prepare(Uri.fromFile(newest))
    }

    private fun dictate() {
        try {
            activity.startActivityForResult(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM), DICTATE)
        } catch (_: Exception) { setImageNote(activity.getString(R.string.voice_unavailable)) }
    }

    fun onResult(request: Int, resultCode: Int, data: Intent?) {
        if (resultCode != Activity.RESULT_OK) return
        when (request) {
            PICK_IMAGE -> data?.data?.let { prepare(it) }
            DICTATE -> {
                val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
                val box = field
                if (spoken.isNotBlank() && box != null) { box.setText((box.text.toString() + " " + spoken).trim()); box.setSelection(box.text.length) }
            }
        }
    }

    private fun prepare(uri: Uri) {
        setImageNote(activity.getString(R.string.chat_preparing))
        worker.execute {
            val outcome = try { ImagePrep.forMuse(activity, uri).first to null } catch (e: IllegalArgumentException) { null to e.message } catch (e: Exception) { null to null }
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                image = outcome.first
                setImageNote(if (outcome.first != null) activity.getString(R.string.chat_photo_ready, outcome.first!!.size / 1024)
                             else outcome.second ?: activity.getString(R.string.chat_image_failed))
            }
        }
    }

    private fun setImageNote(text: String) { imageNote = text; updateImageLabel() }
    private fun updateImageLabel() {
        imageLabel?.let { it.text = imageNote.orEmpty(); it.visibility = if (imageNote.isNullOrEmpty()) View.GONE else View.VISIBLE }
    }
}
