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

    /** The answer in a send result, or "" when Muse gave none ("reply" missing or JSON null, which optString turns into "null"). */
    fun replyText(result: JSONObject): String = if (result.isNull("reply")) "" else result.optString("reply")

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
