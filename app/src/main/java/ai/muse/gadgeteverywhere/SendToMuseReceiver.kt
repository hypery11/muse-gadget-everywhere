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
        // One guarded read of every extra: values unparcel lazily, so a hostile extra can throw here.
        // Any failure is a bad request: nothing is sent and nobody is replied to.
        val reply: PendingIntent?; val given: String; val text: String?; val sessionId: String?; val imageText: String?; val waitS: Int
        try {
            reply = pendingReply(intent)
            given = intent.getStringExtra("key") ?: ""
            text = intent.getStringExtra("text")
            sessionId = intent.getStringExtra("session_id")?.takeIf { it.isNotBlank() }
            imageText = intent.getStringExtra("image_uri")?.takeIf { it.isNotBlank() }
            waitS = (intent.extras?.get("wait_s") as? Number)?.toInt()?.coerceIn(0, 120) ?: 60
        } catch (_: Throwable) { return }
        fun reject(error: String, authed: Boolean = false) = sendReply(app, reply, authed, false, error)

        val settings = try { AppSettings.read(app) } catch (_: Exception) { JSONObject() }
        if (!settings.optBoolean(Automation.KEY_ENABLED, false)) return reject("Automation is off")
        val expected = settings.optString(Automation.KEY_SECRET)
        if (expected.isEmpty() || !MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), given.toByteArray(Charsets.UTF_8))) {
            return reject("Wrong key")
        }
        if (!admit()) return reject("Too many messages", true)
        if (!ShareModel.serviceRunning()) return reject("Service isn't running", true)
        if (text.isNullOrBlank()) return reject("No message text", true)

        val pending = goAsync()
        fun finish() { try { pending.finish() } catch (_: IllegalStateException) { } }
        prep.execute {
            var image: Pair<ByteArray, String>? = null
            try {
                if (imageText != null) {
                    // Read inside the broadcast window: a URI grant can end when the receiver finishes.
                    val uri = try { Uri.parse(imageText) } catch (_: Exception) { null }
                    if (uri == null || !ContentSource.isSafe(app, uri)) { reject("Can't use this image", true); return@execute }
                    image = try { ImagePrep.forMuse(app, uri) } catch (_: Exception) { reject("Can't read this image", true); return@execute }
                }
            } finally { finish() }
            sender.execute {
                val result = try {
                    ChatClient.sender.send(text, image?.first, image?.second, sessionId, waitS)
                } catch (e: Throwable) { JSONObject().put("ok", false).put("error", e.javaClass.simpleName.ifEmpty { "Error" }) }
                if (result.optBoolean("ok")) sendReply(app, reply, true, true, ChatClient.replyText(result))
                else sendReply(app, reply, true, false, result.optString("error").ifBlank { "Failed" })
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun pendingReply(intent: Intent): PendingIntent? = try {
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("reply", PendingIntent::class.java)
        else intent.getParcelableExtra<PendingIntent>("reply")
    } catch (_: Exception) { null }

    /**
     * Firing a caller's PendingIntent runs it as this app. From API 29 to 33 an activity started that way can
     * pass the background-launch checks because we have a window, so any app could launch screens through us.
     * Therefore: API 31+ fires broadcast PendingIntents only; API 29-30 can't tell the type, so fires only after
     * the key check passed; older versions have no such launch check.
     */
    private fun mayFire(reply: PendingIntent, authed: Boolean): Boolean = when {
        Build.VERSION.SDK_INT >= 31 -> reply.isBroadcast
        Build.VERSION.SDK_INT >= 29 -> authed
        else -> true
    }

    private fun sendReply(context: Context, reply: PendingIntent?, authed: Boolean, ok: Boolean, text: String) {
        if (reply == null || !mayFire(reply, authed)) return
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
