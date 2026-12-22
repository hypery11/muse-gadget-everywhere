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
 * What a screen may show of an error. The Python modules and this app report fixed English sentences, which also serve as
 * their codes: a known one is shown from the string resources, in the device's language. Upstream and the runtime can relay
 * texts that carry an exception class name ("the reply stream failed (ClientConnectorError)"), so [safe] shows anything
 * unknown as a generic sentence. What goes back to Muse or another app never passes through here and stays English.
 */
object ErrorText {
    const val GENERIC = "Something went wrong"

    internal val known = mapOf(
        // Chat, voice notes, uploads, history and calls.
        "Not connected to Muse" to R.string.error_not_connected,
        "The Muse did not answer in time" to R.string.error_no_answer,
        "The service gave an unreadable reply" to R.string.error_unreadable_reply,
        "Couldn't send the voice note" to R.string.error_voice_note,
        "That recording can't be sent" to R.string.error_recording,
        "Can't use this image" to R.string.error_image_use,
        "Can't read this image" to R.string.error_image_read,
        "This image is too large" to R.string.error_image_too_large,
        "the file is empty" to R.string.error_file_empty,
        "files must be 8 MiB or less" to R.string.error_file_too_large,
        "A file with this name is already in Muse's files" to R.string.error_file_exists,
        "History isn't available to this device" to R.string.error_history_unavailable,
        "A call is already in progress" to R.string.error_call_in_progress,
        "Couldn't find your Muse's computer; pair again if this keeps happening" to R.string.error_no_computer,
        "Muse didn't pick up in time" to R.string.error_no_pickup,
        "Microphone stopped" to R.string.error_mic_stopped,
        "Couldn't start call audio" to R.string.error_call_audio_start,
        "Call audio stopped" to R.string.error_call_audio_stopped,
        "Video calls aren't available on this device" to R.string.error_no_video,
        "Invalid call options" to R.string.error_call_options,
        // Pairing: BleTransport.
        "no Bluetooth adapter" to R.string.error_ble_no_adapter,
        "Bluetooth is off" to R.string.error_ble_off,
        "BLE advertising not supported" to R.string.error_ble_unsupported,
        "openGattServer failed" to R.string.error_ble_gatt_server,
        "addService failed" to R.string.error_ble_add_service,
        "GATT service registration failed or cancelled" to R.string.error_ble_registration,
        "setup was cancelled" to R.string.error_ble_cancelled,
        // The result of a local command on the controls screen.
        "Start the gadget service first" to R.string.error_service_not_started,
        "Command failed; check service status" to R.string.error_command_failed,
        "card text is too long" to R.string.error_card_too_long,
        "workspace path is required" to R.string.error_path_required,
        "path is outside the workspace" to R.string.error_path_outside,
        "reserved workspace path" to R.string.error_path_reserved,
        "invalid media URL" to R.string.error_url_invalid,
        "only HTTP(S) or workspace files are supported" to R.string.error_url_scheme,
        "workspace file does not exist" to R.string.error_file_missing,
        "No microphone on this device" to R.string.error_no_microphone,
        "No speech recognizer on this device. Install or enable one, for example the Google app." to R.string.error_no_recognizer,
        "No camera on this device" to R.string.error_no_camera,
        // The Alarms and timers page: Alarms and AlarmTimes refuse a new one with these, and Muse gets them as they are.
        "time must be HH:MM on the 24-hour clock" to R.string.error_alarm_time,
        "label must be 100 characters or less" to R.string.error_alarm_label,
    )
    /** The known sentences that carry a number, which is the first group. */
    private val coded = listOf(
        Regex("""The Muse refused the upload \(HTTP (\d{1,3})\)""") to R.string.error_upload_refused,
        Regex("""Muse refused the call \(HTTP (\d{3})\)\. Calls may not be turned on for your account yet\.""") to R.string.error_call_refused,
        Regex("""BLE advertising failed \((-?\d{1,3})\) or cancelled""") to R.string.error_ble_advertising,
        Regex("""at most (\d{1,4}) alarms and timers""") to R.string.error_alarm_count,
        Regex("""seconds must be 1\.\.(\d{1,7})""") to R.string.error_timer_seconds,
    )

    /** The string resource of a known sentence, with the number to format it with if it has one; null for any other text. */
    fun resourceFor(raw: String): Pair<Int, Int?>? {
        known[raw]?.let { return it to null }
        for ((pattern, resource) in coded) pattern.matchEntire(raw)?.let { return resource to it.groupValues[1].toInt() }
        return null
    }

    private fun shown(context: Context, raw: String): String? = resourceFor(raw)?.let { (resource, number) ->
        if (number == null) context.getString(resource) else context.getString(resource, number)
    }

    /** For chat, calls, sharing and pairing: the sentence in the device's language, or the generic one. */
    fun safe(context: Context, raw: String?): String {
        val text = raw?.trim().orEmpty()
        shown(context, text)?.let { return it }
        // Already from the resources: the app's own call errors.
        if (text == context.getString(R.string.call_audio_failed) || text == context.getString(R.string.chat_call_needs_mic)) return text
        // Only the class name inside the parentheses is logged, never the text around it.
        hiddenName.find(text)?.let { android.util.Log.w("ErrorText", "hid ${it.value}") }
        return context.getString(R.string.error_generic)
    }

    /** For screens that show an unknown error as it came: a known one is translated. */
    fun translated(context: Context, raw: String): String = shown(context, raw) ?: raw

    private val hiddenName = Regex("""[A-Z][A-Za-z0-9]*(Error|Exception)""")
}
