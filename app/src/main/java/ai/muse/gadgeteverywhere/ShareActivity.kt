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

/** In-flight state outside the activity, so a rotation never sends twice. */
object ShareModel {
    const val MAX_FILE_BYTES = 8 * 1024 * 1024
    /** Tests replace this; by default the service counts as running unless it is stopped or failed. */
    @Volatile var serviceRunning: () -> Boolean = { GadgetService.lastState != "stopped" && GadgetService.lastState != "error" }
    var token = 0L
    var busy = false
    var done = false
    var status: String? = null
    var statusFailed = false
    var caption = ""
    var screen: ShareActivity? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val app get() = GadgetApplication.app

    fun reset() { token = 0; busy = false; done = false; status = null; statusFailed = false; caption = "" }
    fun begin(newToken: Long) { if (token != newToken) { reset(); token = newToken } }

    /** A result only counts for the share that asked for it; a newer share has its own state. */
    private fun finish(request: Long, text: String, failed: Boolean, ok: Boolean) {
        if (request != token) return
        busy = false; done = ok; status = text; statusFailed = failed
        screen?.render()
    }
    private fun start(text: String) { busy = true; status = text; statusFailed = false; screen?.render() }

    fun sendText(message: String) {
        if (busy || done) return
        val request = token
        start(app.getString(R.string.share_sending))
        ChatClient.send(app, message, null, null) { handleSend(request, it) }
    }

    fun sendPhoto(uri: Uri, caption: String) {
        if (busy || done) return
        val request = token
        start(app.getString(R.string.share_sending))
        worker.execute {
            val prepared = try { ImagePrep.forMuse(app, uri) } catch (e: IllegalArgumentException) {
                main.post { finish(request, e.message ?: app.getString(R.string.chat_image_failed), true, false) }; return@execute
            } catch (_: Exception) {
                main.post { finish(request, app.getString(R.string.chat_image_failed), true, false) }; return@execute
            }
            main.post {
                ChatClient.send(app, caption.ifBlank { app.getString(R.string.chat_photo_only) }, prepared.first, prepared.second) { handleSend(request, it) }
            }
        }
    }

    private fun handleSend(request: Long, result: org.json.JSONObject) {
        if (result.optBoolean("ok")) finish(request, result.optString("reply").ifBlank { app.getString(R.string.chat_no_reply) }, false, true)
        else finish(request, app.getString(R.string.chat_failed, result.optString("error", app.getString(R.string.err_no_detail))), true, false)
    }

    fun saveFile(item: ShareContent.FileItem) {
        if (busy || done) return
        val request = token
        start(app.getString(R.string.share_saving))
        worker.execute {
            val bytes = try { readCapped(app, item.uri) } catch (_: Exception) {
                main.post { finish(request, app.getString(R.string.share_unreadable), true, false) }; return@execute
            }
            if (bytes == null) { main.post { finish(request, app.getString(R.string.share_too_large), true, false) }; return@execute }
            main.post {
                ChatClient.upload(app, item.name, bytes, item.mime) { result ->
                    when {
                        result.optBoolean("ok") -> finish(request, app.getString(R.string.share_saved), false, true)
                        result.optInt("status") == 403 -> finish(request, app.getString(R.string.share_refused), true, false)
                        else -> finish(request, app.getString(R.string.share_upload_failed, result.optString("error", app.getString(R.string.err_no_detail))), true, false)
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = savedInstanceState?.getLong("share_token") ?: System.nanoTime()
        myToken = token
        ShareModel.begin(token)
        content = parse(intent)
        val item = content
        tooLarge = item is ShareContent.FileItem && item.size > ShareModel.MAX_FILE_BYTES
        val (scroll, column) = Ui.screenFrame(this)
        column.addView(Ui.twoToneTitle(this, "Muse", "", 28f))
        val body = Ui.bodyText(this, 16f).apply { setPadding(0, dp(10), 0, dp(6)) }
        val buttons = mutableListOf<View>()
        when (item) {
            is ShareContent.Invalid -> {
                body.text = getString(item.messageRes); body.setTextColor(getColor(R.color.bad))
                column.addView(body)
            }
            is ShareContent.Message -> {
                body.text = item.text.take(2000); column.addView(titled(R.string.share_title_message)); column.addView(body)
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
                column.addView(mainButton(R.string.share_save, "share_save") { ShareModel.saveFile(item) })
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
        snapshot(); outState.putLong("share_token", myToken)
    }
    override fun onResume() { super.onResume(); ShareModel.screen = this; render() }
    override fun onPause() { snapshot(); if (ShareModel.screen === this) ShareModel.screen = null; super.onPause() }
    override fun onDestroy() { if (ShareModel.screen === this) ShareModel.screen = null; super.onDestroy() }

    private fun snapshot() { if (myToken == ShareModel.token) caption?.let { ShareModel.caption = it.text.toString() } }

    private fun titled(res: Int) = Ui.sectionTitle(this, getString(res))
    private fun captionField(hint: Int): View {
        val field = Ui.field(this, getString(hint), true).apply { setText(ShareModel.caption); tag = "share_caption" }
        caption = field; return field
    }
    private fun mainButton(label: Int, tag: String, action: () -> Unit): Button {
        val b = Ui.primaryButton(this, getString(label)).apply { this.tag = tag; setOnClickListener { snapshot(); action() } }
        main = b; return b
    }

    private fun send(item: ShareContent) {
        if (!ShareModel.serviceRunning()) return
        when (item) {
            is ShareContent.Message -> ShareModel.sendText(if (ShareModel.caption.isBlank()) item.text else ShareModel.caption.trim() + "\n\n" + item.text)
            is ShareContent.Photo -> ShareModel.sendPhoto(item.uri, ShareModel.caption.trim())
            else -> {}
        }
    }

    internal fun render() {
        val running = ShareModel.serviceRunning()
        notice?.visibility = if (running) View.GONE else View.VISIBLE
        openApp?.visibility = if (running) View.GONE else View.VISIBLE
        val shownStatus = ShareModel.status ?: if (tooLarge) getString(R.string.share_too_large) else null
        statusView?.text = shownStatus ?: ""
        statusView?.setTextColor(getColor(if (ShareModel.statusFailed || (ShareModel.status == null && tooLarge)) R.color.bad else R.color.ink))
        statusView?.visibility = if (shownStatus == null) View.GONE else View.VISIBLE
        main?.isEnabled = running && !ShareModel.busy && !ShareModel.done && !(tooLarge)
        caption?.isEnabled = !ShareModel.busy && !ShareModel.done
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
            if (type == "text/plain" && !text.isNullOrBlank()) return ShareContent.Message(text)
            if (stream == null) return if (type != "text/plain" && !type.startsWith("image/") && !text.isNullOrBlank()) ShareContent.Message(text) else ShareContent.Invalid()
            if (!isSafeSource(ctx, stream)) return ShareContent.Invalid(R.string.share_unsafe)
            return if (type.startsWith("image/")) ShareContent.Photo(stream) else fileOf(stream, type, ctx)
        }

        /** Only content:// from another app: file:// and this app's own providers would expose its private files. */
        internal fun isSafeSource(context: Context, uri: Uri): Boolean {
            if (uri.scheme != "content") return false
            val authority = uri.authority?.takeIf { it.isNotEmpty() && '@' !in it } ?: return false
            val owner = try { context.packageManager.resolveContentProvider(authority, 0)?.packageName } catch (_: Exception) { null }
            return owner != null && owner != context.packageName
        }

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
