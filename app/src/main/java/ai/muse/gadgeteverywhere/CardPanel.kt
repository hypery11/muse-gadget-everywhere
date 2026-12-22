package ai.muse.gadgeteverywhere

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** A screen of this app that shows what Muse asked for. screen.clear and the end of the service close that, which need not be the screen. */
interface MuseScreen { fun closeMuseScreen() }

/**
 * Muse's card: title, text, picture, buttons and Close. Main thread. It is only a view: the window, the
 * Back key and the screen staying on belong to whoever shows it, and [onClose] ends it.
 */
class CardPanel(
    private val activity: Activity,
    val request: JSONObject,
    private val owner: MuseScreen,
    /** A card of the app's own, not Muse's: there is nobody to tell about it. */
    local: Boolean = false,
    private val onClose: () -> Unit,
) {
    private val bridge = if (local) null else checkNotNull(DeviceBridge.current)
    private val handler = Handler(Looper.getMainLooper())
    private val job = request.optString("job_id")
    private val title = request.optString("title", activity.getString(R.string.app_name))
    private val imageSource = request.optString("image")
    private var worker: java.util.concurrent.ExecutorService? = null
    private var download: Future<*>? = null
    private var imageBitmap: Bitmap? = null
    private var picture: ImageView? = null
    private val timeLimit = Runnable { onClose() }
    private var released = false

    val root: View = build()

    private fun build(): View {
        val (scroll, content) = Ui.screenFrame(activity)
        content.addView(Ui.twoToneTitle(activity, title, "", 30f))
        content.addView(Ui.bodyText(activity, 23f).apply { text = request.optString("text") })
        if (imageSource.isNotBlank()) {
            picture = ImageView(activity).apply {
                adjustViewBounds = true
                contentDescription = title
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            content.addView(picture)
        }
        val buttons = request.optJSONArray("buttons") ?: JSONArray()
        for (i in 0 until buttons.length()) {
            val button = buttons.getJSONObject(i)
            content.addView(Ui.primaryButton(activity, button.getString("label")).apply {
                setOnClickListener {
                    bridge?.emit("screen.action", JSONObject().put("job_id", job).put("id", button.getString("id")))
                }
            })
        }
        content.addView(Ui.secondaryButton(activity, activity.getString(R.string.close_screen)).apply {
            setOnClickListener { onClose() }
            post { requestFocus() }
        })
        return scroll
    }

    /** Once, when [root] is on the screen: says so to Muse, and starts the picture and the time limit. */
    fun open() {
        val bridge = bridge ?: return
        bridge.museScreen = java.lang.ref.WeakReference(owner)
        bridge.screen = JSONObject().put("state", "rendered").put("mode", "card").put("job_id", job)
            .put("title", title).put("text", request.optString("text"))
            .put("image_state", if (imageSource.isBlank()) "none" else "loading")
        picture?.let { loadPicture(it) }
        bridge.emit("screen.shown", JSONObject().put("job_id", job))
        if (request.has("ttl_s")) handler.postDelayed(timeLimit, request.getLong("ttl_s") * 1000)
    }

    /** Stops both. The screen's state becomes "hidden" only if no other Muse screen has taken over. */
    fun release() {
        released = true
        handler.removeCallbacks(timeLimit)
        download?.cancel(true)
        worker?.shutdownNow()
        if (bridge != null && bridge.museScreen.get() === owner) {
            bridge.museScreen.clear()
            bridge.screen = JSONObject().put("state", "hidden").put("job_id", job)
        }
        // The view can still be drawn until its window is detached; let GC
        // release the current bitmap rather than recycling under the renderer.
        imageBitmap = null
    }

    private fun loadPicture(view: ImageView) {
        val executor = Executors.newSingleThreadExecutor().also { worker = it }
        download = executor.submit {
            try {
                val bitmap = loadImage(imageSource)
                handler.post {
                    if (released) bitmap.recycle()
                    else {
                        view.setImageBitmap(bitmap)
                        imageBitmap = bitmap
                        bridge?.screen?.put("image_state", "rendered")
                    }
                }
            } catch (_: Exception) {
                handler.post {
                    if (!released) {
                        bridge?.screen?.put("image_state", "error")
                        bridge?.emit("screen.error", JSONObject().put("job_id", job).put("error", "image unavailable"))
                    }
                }
            }
        }
    }

    private fun loadImage(source: String): Bitmap {
        val uri = DeviceBridge.resourceUri(activity, source)
        val data = if (uri.scheme == "file") java.io.File(requireNotNull(uri.path)).inputStream().use { boundedRead(it) }
        else {
            var url = URL(source)
            var bytes: ByteArray? = null
            repeat(5) {
                if (bytes == null) {
                    val connection = url.openConnection() as HttpURLConnection
                    connection.connectTimeout = 8000
                    connection.readTimeout = 8000
                    connection.instanceFollowRedirects = false
                    try {
                        if (connection.responseCode in 300..399) {
                            val redirected = URL(url, connection.getHeaderField("Location") ?: error("missing redirect"))
                            DeviceBridge.resourceUri(activity, redirected.toString())
                            require(url.protocol != "https" || redirected.protocol == "https") { "HTTPS downgrade" }
                            url = redirected
                        } else {
                            require(connection.responseCode in 200..299) { "image HTTP failure" }
                            bytes = connection.inputStream.use { boundedRead(it) }
                        }
                    } finally { connection.disconnect() }
                }
            }
            bytes ?: error("too many image redirects")
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        require(bounds.outWidth in 1..16000 && bounds.outHeight in 1..16000)
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (bounds.outWidth / options.inSampleSize > 2048 || bounds.outHeight / options.inSampleSize > 2048) options.inSampleSize *= 2
        return BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: error("image decode failed")
    }
    private fun boundedRead(input: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            check(!Thread.currentThread().isInterrupted)
            val n = input.read(buffer)
            if (n < 0) break
            require(out.size() + n <= 8 * 1024 * 1024) { "image exceeds 8 MiB" }
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}
