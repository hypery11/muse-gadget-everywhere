package ai.muse.gadgeteverywhere

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.chaquo.python.Python
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/** What the chat screens, the share target and the receiver talk to; tests swap in a counting stand-in. */
interface ChatSender {
    fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): JSONObject
    fun sendVoice(wav: ByteArray, waitS: Int): JSONObject
    fun upload(name: String, bytes: ByteArray, mime: String): JSONObject
    fun history(limit: Int): JSONObject
}

/** What the live subscription reports. Called on the subscription's own thread; never log what it carries. */
interface ChatListener {
    fun onUser(text: String)
    fun onReply(messageId: String, text: String, done: Boolean)
    /** [text] is fixed wording, never anything Muse sent. */
    fun onEnded(text: String)
}

/** One open subscription. [sending] and [sent] wrap every send the page makes so our own messages aren't shown again. */
interface ChatSubscription {
    fun sending()
    fun sent(responseJson: String?)
    fun close()
}

/** Opens a subscription, or returns null when there is nothing to subscribe to (no connected service). May block; call off the main thread. */
fun interface ChatSubscriber {
    fun subscribe(listener: ChatListener): ChatSubscription?
}

/** Chat with the Muse through the shared Python module. Workers do the waiting; callbacks run on the main thread. */
object ChatClient {
    private val workers = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    private fun failure(error: String) = JSONObject().put("ok", false).put("error", error)
    /** Only fixed text or the exception class name; never message or reply content. */
    private fun failure(e: Throwable) = failure(e.javaClass.simpleName.ifEmpty { "Error" })

    private object PythonSender : ChatSender {
        private fun chat(): com.chaquo.python.PyObject {
            Startup.ensurePython(GadgetApplication.app)
            return Python.getInstance().getModule("androidtv.chat")
        }
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): JSONObject = try {
            val module = chat()
            val payload = if (image != null && mime != null) {
                try { module.callAttr("image_payload_json", image, mime, "photo.jpg").toString() }
                catch (_: Exception) { return failure("Can't use this image") }
            } else null
            JSONObject(module.callAttr("send_json", text, payload, sessionId, waitS).toString())
        } catch (e: Exception) { failure(e) }
        override fun sendVoice(wav: ByteArray, waitS: Int): JSONObject = try {
            JSONObject(chat().callAttr("send_voice_json", wav, waitS).toString())
        } catch (_: Exception) { failure("Couldn't send the voice note") }
        override fun upload(name: String, bytes: ByteArray, mime: String): JSONObject = try {
            JSONObject(chat().callAttr("upload_json", name, bytes, mime).toString())
        } catch (e: Exception) { failure(e) }
        override fun history(limit: Int): JSONObject = try {
            JSONObject(chat().callAttr("history_json", limit).toString())
        } catch (e: Exception) { failure(e).put("status", 0).put("messages", JSONArray()) }
    }

    /** Subscribes through Python's live_chat, and only while the service is connected. Device tests replace [ChatModel.subscriber]. */
    object PythonSubscriber : ChatSubscriber {
        override fun subscribe(listener: ChatListener): ChatSubscription? {
            val state = DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState
            if (state != "connected") return null
            return try {
                Startup.ensurePython(GadgetApplication.app)
                val sub = Python.getInstance().getModule("androidtv.live_chat").callAttr("subscribe", listener)
                object : ChatSubscription {
                    override fun sending() { try { sub.callAttr("sending") } catch (_: Exception) { } }
                    override fun sent(responseJson: String?) { try { sub.callAttr("sent", responseJson) } catch (_: Exception) { } }
                    override fun close() { try { sub.callAttr("close") } catch (_: Exception) { } }
                }
            } catch (_: Exception) { null }
        }
    }

    /** The answer in a send result, or "" when Muse gave none ("reply" missing or JSON null, which optString turns into "null"). */
    fun replyText(result: JSONObject): String = if (result.isNull("reply")) "" else result.optString("reply")

    /**
     * The id the Muse acknowledged a sent message with, read as upstream's `_acknowledged_message_ids` reads the
     * acknowledgement (`{"response": {"result": {"message_id": …}}}`): the response's "result" (the response itself when
     * it has none), its non-empty string "message_id". The "reply_to_message_id" is the older message this one follows up,
     * not this message, so it is not read. As live_chat.sent, only an ok result counts.
     */
    fun acknowledgedId(result: JSONObject): String? {
        if (!result.optBoolean("ok")) return null
        val response = result.optJSONObject("response") ?: return null
        val ack = if (response.has("result")) response.optJSONObject("result") ?: return null else response
        return (ack.opt("message_id") as? String)?.ifEmpty { null }
    }

    /** The default talks to Python; device tests replace it so they never reach a real Muse. */
    @Volatile var sender: ChatSender = PythonSender

    private fun background(context: Context, done: (JSONObject) -> Unit, work: (ChatSender) -> JSONObject) {
        workers.execute {
            val result = try { work(sender) } catch (e: Throwable) { failure(e) }
            main.post { done(result) }
        }
    }

    fun send(context: Context, text: String, image: ByteArray?, mime: String?, done: (JSONObject) -> Unit) =
        background(context, done) { it.send(text, image, mime, null, 120) }
    fun sendVoice(context: Context, wav: ByteArray, done: (JSONObject) -> Unit) =
        background(context, done) { it.sendVoice(wav, 120) }
    fun history(context: Context, done: (JSONObject) -> Unit) = background(context, done) { it.history(20) }
    fun upload(context: Context, name: String, bytes: ByteArray, mime: String, done: (JSONObject) -> Unit) =
        background(context, done) { it.upload(name, bytes, mime) }
}

/**
 * What a screen may show of a result's "error". Upstream and the runtime can relay texts that carry an exception class name
 * ("the reply stream failed (ClientConnectorError)"), so only the fixed texts below pass through; anything else is [GENERIC].
 */
object ErrorText {
    const val GENERIC = "Something went wrong"

    /** Every fixed error the Python modules and this app produce for chat, voice notes, uploads, history and calls. */
    private val known = setOf(
        "Not connected to Muse",
        "The Muse did not answer in time",
        "The service gave an unreadable reply",
        "Couldn't send the voice note",
        "That recording can't be sent",
        "Can't use this image",
        "Can't read this image",
        "This image is too large",
        "the file is empty",
        "files must be 8 MiB or less",
        "A file with this name is already in Muse's files",
        "History isn't available to this device",
        "A call is already in progress",
        "Couldn't find your Muse's computer; pair again if this keeps happening",
        "Muse didn't pick up in time",
        "Microphone stopped",
        "Couldn't start call audio",
        "Call audio stopped",
        "Video calls aren't available on this device",
        "Invalid call options",
    )
    private val refused = Regex("""The Muse refused the upload \(HTTP \d{1,3}\)|Muse refused the call \(HTTP \d{3}\)\. Calls may not be turned on for your account yet\.""")

    fun safe(context: Context, raw: String?): String {
        val text = raw?.trim().orEmpty()
        return when {
            text.isEmpty() -> GENERIC
            text in known || refused.matches(text) -> text
            text == context.getString(R.string.call_audio_failed) || text == context.getString(R.string.chat_call_needs_mic) -> text
            else -> {
                // Only the class name inside the parentheses is logged, never the text around it.
                hiddenName.find(text)?.let { android.util.Log.w("ErrorText", "hid ${it.value}") }
                GENERIC
            }
        }
    }
    private val hiddenName = Regex("""[A-Z][A-Za-z0-9]*(Error|Exception)""")
}
