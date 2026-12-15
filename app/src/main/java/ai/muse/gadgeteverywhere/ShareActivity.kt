package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/** What a share request carries. Nothing is read or sent until the user presses the button. */
sealed class ShareContent {
    class Message(val text: String) : ShareContent()
    class Photo(val uri: Uri) : ShareContent()
    class FileItem(val uri: Uri, val name: String, val size: Long, val mime: String) : ShareContent()
    class Invalid(val messageRes: Int = R.string.share_nothing) : ShareContent()
}

/** In-flight state outside the activities, one entry per share (keyed by its token), so a rotation never sends twice and shares never mix. */
object ShareModel {
    const val MAX_FILE_BYTES = 8 * 1024 * 1024
    /** Shared text up to this many UTF-8 bytes is shown in full and can be sent; longer text is refused. */
    const val MAX_TEXT_BYTES = 32 * 1024
    /** Tests replace this; by default the service counts as running unless it is stopped or failed. */
    @Volatile var serviceRunning: () -> Boolean = { GadgetService.lastState != "stopped" && GadgetService.lastState != "error" }

    class Entry(val token: Long) {
        var busy = false
        var done = false
        /** The message or file was handed to the Muse; saved with the screen so a restored share is not sent again. */
        var sent = false
        /** Restored after the process was recycled while the request was in flight: unknown whether it arrived. */
        var maybe = false
        var status: String? = null
        var statusFailed = false
        var caption = ""
        /** The instance showing this share right now, if any. */
        var screen: ShareActivity? = null
        /** Its activity is finished: drop the entry once nothing is in flight. */
        var abandoned = false
    }

    private val entries = HashMap<Long, Entry>()
    private val worker = Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val app get() = GadgetApplication.app

    fun reset() { entries.clear() }
    fun entry(token: Long): Entry = entries.getOrPut(token) { Entry(token) }
    internal fun size() = entries.size
    /** The activity of this share is gone for good; keep the entry only while a request is still running. */
    fun abandon(entry: Entry) { entry.screen = null; entry.abandoned = true; if (!entry.busy) entries.remove(entry.token) }

    /** A result lands on the share that asked for it, shown only if its activity is attached. */
    private fun finish(entry: Entry, text: String, failed: Boolean, ok: Boolean) {
        entry.busy = false; entry.done = ok; if (!ok) entry.sent = false; entry.status = text; entry.statusFailed = failed
        entry.screen?.render()
        if (entry.abandoned) entries.remove(entry.token)
    }
    private fun start(entry: Entry, text: String) { entry.busy = true; entry.status = text; entry.statusFailed = false; entry.screen?.render() }

    fun sendText(entry: Entry, message: String) {
        if (entry.busy || entry.done) return
        start(entry, app.getString(R.string.share_sending))
        entry.sent = true
        ChatClient.send(app, message, null, null) { handleSend(entry, it) }
    }

    fun sendPhoto(entry: Entry, uri: Uri, caption: String) {
        if (entry.busy || entry.done) return
        start(entry, app.getString(R.string.share_sending))
        worker.execute {
            val prepared = try { ImagePrep.forMuse(app, uri) } catch (e: IllegalArgumentException) {
                main.post { finish(entry, e.message?.let { m -> ErrorText.safe(app, m) } ?: app.getString(R.string.chat_image_failed), true, false) }; return@execute
            } catch (_: Throwable) {  // an Error escaping an executor task would end the process
                main.post { finish(entry, app.getString(R.string.chat_image_failed), true, false) }; return@execute
            }
            main.post {
                entry.sent = true
                ChatClient.send(app, caption.ifBlank { app.getString(R.string.chat_photo_only) }, prepared.first, prepared.second) { handleSend(entry, it) }
            }
        }
    }

    private fun handleSend(entry: Entry, result: org.json.JSONObject) {
        if (result.optBoolean("ok")) finish(entry, ChatClient.replyText(result).ifBlank { app.getString(R.string.chat_no_reply) }, false, true)
        else finish(entry, app.getString(R.string.chat_failed, ErrorText.safe(app, result.optString("error", app.getString(R.string.err_no_detail)))), true, false)
    }

    fun saveFile(entry: Entry, item: ShareContent.FileItem) {
        if (entry.busy || entry.done) return
        start(entry, app.getString(R.string.share_saving))
        worker.execute {
            val bytes = try { readCapped(app, item.uri) } catch (_: Exception) {
                main.post { finish(entry, app.getString(R.string.share_unreadable), true, false) }; return@execute
            }
            if (bytes == null) { main.post { finish(entry, app.getString(R.string.share_too_large), true, false) }; return@execute }
            main.post {
                entry.sent = true
                ChatClient.upload(app, item.name, bytes, item.mime) { result ->
                    when {
                        result.optBoolean("ok") -> finish(entry, app.getString(R.string.share_saved), false, true)
                        result.optInt("status") == 403 -> finish(entry, app.getString(R.string.share_refused), true, false)
                        else -> finish(entry, app.getString(R.string.share_upload_failed, ErrorText.safe(app, result.optString("error", app.getString(R.string.err_no_detail)))), true, false)
                    }
                }
            }
        }
    }

    /** Reads at most MAX_FILE_BYTES + 1 bytes; null means the file is larger than the limit. */
    internal fun readCapped(context: Context, uri: Uri): ByteArray? {
        val input = context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("no stream")
        input.use {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (total <= MAX_FILE_BYTES) {
                val n = it.read(buffer, 0, minOf(buffer.size, MAX_FILE_BYTES + 1 - total))
                if (n < 0) break
                out.write(buffer, 0, n); total += n
            }
            return if (total > MAX_FILE_BYTES) null else out.toByteArray()
        }
    }
}

/**
 * Opens at the top: until the first key or touch, focus moving to a field further down (the caption sits below
 * the whole shared text) does not scroll the page, so the preview is read from its first line.
 */
private class TopScrollView(context: Context) : android.widget.ScrollView(context) {
    private var untouched = true
    override fun computeScrollDeltaToGetChildRectOnScreen(rect: android.graphics.Rect?): Int = if (untouched) 0 else super.computeScrollDeltaToGetChildRectOnScreen(rect)
    override fun dispatchKeyEvent(event: android.view.KeyEvent?): Boolean { untouched = false; return super.dispatchKeyEvent(event) }
    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean { untouched = false; return super.dispatchTouchEvent(ev) }
}

/** The share target: text and photos go to the main chat, other files go to the Muse's file area. */
class ShareActivity : Activity() {
    private var content: ShareContent = ShareContent.Invalid()
    private var caption: EditText? = null
    private var main: Button? = null
    private var openApp: Button? = null
    private var notice: TextView? = null
    private var statusView: TextView? = null
    private var preview: ImageView? = null
    private var tooLarge = false
    private var myToken = 0L
    internal lateinit var state: ShareModel.Entry

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = savedInstanceState?.getLong("share_token") ?: System.nanoTime()
        myToken = token
        state = ShareModel.entry(token)
        // A share that was sent before the process was recycled must not go out a second time.
        if (savedInstanceState?.getBoolean("share_sent") == true && !state.done) {
            val sure = savedInstanceState.getBoolean("share_done")
            state.done = true; state.sent = true; state.maybe = !sure; state.statusFailed = false
            state.status = getString(if (sure) R.string.share_already_sent else R.string.share_maybe_sent)
        }
        if (streamOf(intent) == null) { show(parse(intent)); return }
        // Reading the other app's provider (query, getType) can be slow: do it off the main thread, "Loading…" meanwhile.
        val (frame, column) = Ui.screenFrame(this)
        column.addView(Ui.twoToneTitle(this, "Muse", "", 28f))
        column.addView(Ui.bodyText(this, 16f).apply { text = getString(R.string.share_loading); tag = "share_loading"; setPadding(0, dp(10), 0, dp(6)) })
        setContentView(frame)
        val request = intent
        Thread {
            val parsed = try { parse(request) } catch (_: Throwable) { ShareContent.Invalid() }
            runOnUiThread { if (!isDestroyed && !isFinishing) show(parsed) }
        }.start()
    }

    private fun show(parsed: ShareContent) {
        content = parsed
        val item = content
        tooLarge = item is ShareContent.FileItem && item.size > ShareModel.MAX_FILE_BYTES
        val (scroll, column) = Ui.screenFrame(this, TopScrollView(this))
        column.addView(Ui.twoToneTitle(this, "Muse", "", 28f))
        val body = Ui.bodyText(this, 16f).apply { setPadding(0, dp(10), 0, dp(6)) }
        val buttons = mutableListOf<View>()
        when (item) {
            is ShareContent.Invalid -> {
                body.text = getString(item.messageRes); body.setTextColor(getColor(R.color.bad))
                column.addView(body)
            }
            is ShareContent.Message -> {
                // The preview is the only consent on this path, so all of the text is shown; the page scrolls.
                body.text = item.text; column.addView(titled(R.string.share_title_message)); column.addView(body)
                column.addView(captionField(R.string.share_caption_hint))
                column.addView(mainButton(R.string.chat_send, "share_send") { send(item) })
            }
            is ShareContent.Photo -> {
                column.addView(titled(R.string.share_title_message))
                body.text = getString(R.string.share_photo_line); column.addView(body)
                preview = ImageView(this).apply { adjustViewBounds = true; maxHeight = dp(240); layoutParams = LinearLayout.LayoutParams(-2, -2) }
                column.addView(preview); loadPreview(item.uri)
                column.addView(captionField(R.string.share_caption_hint))
                column.addView(mainButton(R.string.chat_send, "share_send") { send(item) })
            }
            is ShareContent.FileItem -> {
                column.addView(titled(R.string.share_title_file))
                val size = if (item.size >= 0) android.text.format.Formatter.formatShortFileSize(this, item.size) else getString(R.string.share_size_unknown)
                body.text = getString(R.string.share_file_line, item.name, size); column.addView(body)
                column.addView(mainButton(R.string.share_save, "share_save") { ShareModel.saveFile(state, item) })
            }
        }
        if (item !is ShareContent.Invalid) {
            notice = Ui.bodyText(this, 15f).apply { tag = "share_notice"; setTextColor(getColor(R.color.bad)); setPadding(0, dp(12), 0, 0); text = getString(R.string.share_start_first) }
            column.addView(notice)
            openApp = Ui.secondaryButton(this, getString(R.string.share_open_app)).apply {
                tag = "share_open_app"
                setOnClickListener { startActivity(Intent(this@ShareActivity, ControlActivity::class.java)) }
            }
            column.addView(openApp)
        }
        statusView = Ui.bodyText(this, 16f).apply {
            setPadding(0, dp(14), 0, 0); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        column.addView(statusView)
        listOfNotNull<View>(caption, main, openApp).forEach { it.id = if (it.id == View.NO_ID) View.generateViewId() else it.id }
        setContentView(scroll)
        render()
        (caption ?: main?.takeIf { it.isEnabled } ?: openApp)?.requestFocus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        snapshot(); outState.putLong("share_token", myToken); outState.putBoolean("share_done", state.done && !state.maybe)
        outState.putBoolean("share_sent", state.sent || state.done)
    }
    override fun onResume() { super.onResume(); state.screen = this; render() }
    override fun onPause() { snapshot(); if (state.screen === this) state.screen = null; super.onPause() }
    override fun onDestroy() {
        if (state.screen === this) state.screen = null
        if (isFinishing) ShareModel.abandon(state)
        super.onDestroy()
    }

    private fun snapshot() { caption?.let { state.caption = it.text.toString() } }

    private fun titled(res: Int) = Ui.sectionTitle(this, getString(res))
    private fun captionField(hint: Int): View {
        val field = Ui.field(this, getString(hint), true).apply {
            setText(state.caption); tag = "share_caption"
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { snapshot(); render() }   // the limit counts the caption
            })
        }
        caption = field; return field
    }
    private fun mainButton(label: Int, tag: String, action: () -> Unit): Button {
        val b = Ui.primaryButton(this, getString(label)).apply { this.tag = tag; setOnClickListener { snapshot(); action() } }
        main = b; return b
    }

    /** What goes out for a shared text: the caption (if any) above it. Its UTF-8 size is what the limit counts. */
    private fun composed(item: ShareContent.Message) = if (state.caption.isBlank()) item.text else state.caption.trim() + "\n\n" + item.text
    private fun overLimit(): Boolean {
        val item = content as? ShareContent.Message ?: return false
        return composed(item).toByteArray(Charsets.UTF_8).size > ShareModel.MAX_TEXT_BYTES
    }

    private fun send(item: ShareContent) {
        if (!ShareModel.serviceRunning() || overLimit()) return
        when (item) {
            is ShareContent.Message -> ShareModel.sendText(state, composed(item))
            is ShareContent.Photo -> ShareModel.sendPhoto(state, item.uri, state.caption.trim())
            else -> {}
        }
    }

    internal fun render() {
        val running = ShareModel.serviceRunning()
        notice?.visibility = if (running) View.GONE else View.VISIBLE
        openApp?.visibility = if (running) View.GONE else View.VISIBLE
        val tooLong = overLimit()
        val shownStatus = state.status ?: if (tooLarge) getString(R.string.share_too_large) else if (tooLong) getString(R.string.share_text_too_long) else null
        statusView?.text = shownStatus ?: ""
        statusView?.setTextColor(getColor(if (state.statusFailed || (state.status == null && (tooLarge || tooLong))) R.color.bad else R.color.ink))
        statusView?.visibility = if (shownStatus == null) View.GONE else View.VISIBLE
        main?.isEnabled = running && !state.busy && !state.done && !tooLarge && !tooLong
        caption?.isEnabled = !state.busy && !state.done
        // D-pad order: caption, the main button, then Open the app; only views that can take focus.
        val order = listOfNotNull<View>(caption, main, openApp).filter { it.isEnabled && it.visibility == View.VISIBLE }
        for (v in listOfNotNull<View>(caption, main, openApp)) { v.nextFocusDownId = View.NO_ID; v.nextFocusForwardId = View.NO_ID }
        order.forEachIndexed { i, v -> if (i + 1 < order.size) { v.nextFocusDownId = order[i + 1].id; v.nextFocusForwardId = order[i + 1].id } }
    }

    private fun loadPreview(uri: Uri) {
        Thread {
            val bitmap: Bitmap? = try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 480) sample *= 2
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            } catch (_: Throwable) { null }
            runOnUiThread { if (!isDestroyed && bitmap != null) preview?.setImageBitmap(bitmap) }
        }.start()
    }

    companion object {
        @Suppress("DEPRECATION")
        private fun streamOf(intent: Intent): Uri? = try {
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        } catch (_: Exception) { null }

        internal fun parse(intent: Intent?, context: Context? = null): ShareContent {
            val ctx = context ?: GadgetApplication.app
            if (intent == null || intent.action != Intent.ACTION_SEND) return ShareContent.Invalid()
            val type = intent.type?.lowercase()?.substringBefore(';')?.trim() ?: return ShareContent.Invalid()
            val stream = streamOf(intent)
            val text = try { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() } catch (_: Exception) { null }
            if (type == "text/plain" && !text.isNullOrBlank()) return message(text)
            if (stream == null) return if (type != "text/plain" && !type.startsWith("image/") && !text.isNullOrBlank()) message(text) else ShareContent.Invalid()
            if (!ContentSource.isSafe(ctx, stream)) return ShareContent.Invalid(R.string.share_unsafe)
            return if (type.startsWith("image/")) ShareContent.Photo(stream) else fileOf(stream, type, ctx)
        }

        private fun message(text: String): ShareContent =
            if (text.toByteArray(Charsets.UTF_8).size > ShareModel.MAX_TEXT_BYTES) ShareContent.Invalid(R.string.share_text_too_long)
            else ShareContent.Message(text)

        private fun fileOf(uri: Uri, type: String, context: Context): ShareContent {
            var name: String? = null
            var size = -1L
            try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (n >= 0 && !c.isNull(n)) name = c.getString(n)
                        val s = c.getColumnIndex(OpenableColumns.SIZE); if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                    }
                }
            } catch (_: Exception) { }
            val shown = (name ?: uri.lastPathSegment)?.substringAfterLast('/')?.ifBlank { null } ?: "shared-file"
            val mime = (try { context.contentResolver.getType(uri) } catch (_: Exception) { null } ?: type).let { if (it == "*/*") "application/octet-stream" else it }
            return ShareContent.FileItem(uri, shown, size, mime)
        }
    }
}
