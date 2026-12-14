package ai.muse.gadgeteverywhere

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors

/** Key and switch for the automation entry point; both live in the private settings. */
object Automation {
    const val ACTION = "ai.muse.gadgeteverywhere.action.SEND_TO_MUSE"
    const val KEY_ENABLED = "automation_api"
    const val KEY_SECRET = "automation_key"

    fun newKey(): String {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Lets another app send one message to the Muse. Off by default; every call must carry the key.
 * The key, the message and the reply are never logged.
 */
class SendToMuseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Automation.ACTION) return
        val app = context.applicationContext
        val reply = pendingReply(intent)
        fun reject(error: String) = sendReply(app, reply, false, error)

        val settings = try { AppSettings.read(app) } catch (_: Exception) { JSONObject() }
        if (!settings.optBoolean(Automation.KEY_ENABLED, false)) return reject("Automation is off")
        val expected = settings.optString(Automation.KEY_SECRET)
        val given = intent.getStringExtra("key") ?: ""
        if (expected.isEmpty() || !MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), given.toByteArray(Charsets.UTF_8))) {
            return reject("Wrong key")
        }
        if (!admit()) return reject("Too many messages")
        if (!ShareModel.serviceRunning()) return reject("Service isn't running")
        val text = intent.getStringExtra("text")
        if (text.isNullOrBlank()) return reject("No message text")
        val sessionId = intent.getStringExtra("session_id")?.takeIf { it.isNotBlank() }
        val waitS = (intent.extras?.get("wait_s") as? Number)?.toInt()?.coerceIn(0, 120) ?: 60
        val imageText = intent.getStringExtra("image_uri")?.takeIf { it.isNotBlank() }

        val pending = goAsync()
        fun finish() { try { pending.finish() } catch (_: IllegalStateException) { } }
        prep.execute {
            var image: Pair<ByteArray, String>? = null
            try {
                if (imageText != null) {
                    // Read inside the broadcast window: a URI grant can end when the receiver finishes.
                    val uri = try { Uri.parse(imageText) } catch (_: Exception) { null }
                    if (uri == null || !ContentSource.isSafe(app, uri)) { reject("Can't use this image"); return@execute }
                    image = try { ImagePrep.forMuse(app, uri) } catch (e: IllegalArgumentException) {
                        reject(e.message ?: "Can't read this image"); return@execute
                    } catch (_: Exception) { reject("Can't read this image"); return@execute }
                }
            } finally { finish() }
            sender.execute {
                val result = try {
                    ChatClient.sender.send(text, image?.first, image?.second, sessionId, waitS)
                } catch (e: Throwable) { JSONObject().put("ok", false).put("error", e.javaClass.simpleName.ifEmpty { "Error" }) }
                if (result.optBoolean("ok")) sendReply(app, reply, true, result.optString("reply"))
                else sendReply(app, reply, false, result.optString("error").ifBlank { "Failed" })
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun pendingReply(intent: Intent): PendingIntent? = try {
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("reply", PendingIntent::class.java)
        else intent.getParcelableExtra<PendingIntent>("reply")
    } catch (_: Exception) { null }

    private fun sendReply(context: Context, reply: PendingIntent?, ok: Boolean, text: String) {
        if (reply == null) return
        val fillIn = Intent().putExtra("ok", ok).putExtra(if (ok) "reply" else "error", text)
        try { reply.send(context, 0, fillIn) } catch (_: PendingIntent.CanceledException) { } catch (_: Exception) { }
    }

    companion object {
        const val LIMIT = 30
        const val WINDOW_MS = 60_000L
        private val prep = Executors.newFixedThreadPool(2)
        private val sender = Executors.newFixedThreadPool(4)
        private val stamps = ArrayDeque<Long>()
        @Volatile internal var clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }

        /** Sliding window over the calls that passed the key check; wrong keys never reach here. */
        @Synchronized private fun admit(): Boolean {
            val now = clock()
            while (stamps.isNotEmpty() && now - stamps.first() >= WINDOW_MS) stamps.removeFirst()
            if (stamps.size >= LIMIT) return false
            stamps.addLast(now); return true
        }
        @Synchronized internal fun resetLimiter() { stamps.clear() }
    }
}
