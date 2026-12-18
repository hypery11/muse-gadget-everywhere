package ai.muse.gadgeteverywhere

import android.os.Handler
import android.os.Looper
import com.chaquo.python.Python
import org.json.JSONObject

/**
 * Whether something native works on this device: {"ok":bool,"error":class name or ""}. Hey Muse and video calls each have one.
 * [ask] loads the library, and may have to start Python first, so it is asked once and never on the main thread. [changed] is
 * called when the answer is there.
 */
internal class EngineStatus(private val ask: () -> JSONObject, private val changed: () -> Unit) {
    @Volatile private var answer: JSONObject? = null

    /** False until the answer is there, too. */
    val ok: Boolean get() = answer?.optBoolean("ok") == true
    /** The class name of what is missing; empty when it works, and until the answer is there. */
    val error: String get() = answer?.optString("error").orEmpty()

    /** The answer, asked for if nobody has yet; whoever comes meanwhile waits for the same one. Worker threads only. */
    fun check(): JSONObject {
        answer?.let { return it }
        val said = synchronized(this) {
            answer?.let { return it }
            (try { ask() } catch (e: Throwable) { JSONObject().put("ok", false).put("error", e.javaClass.simpleName) }).also { answer = it }
        }
        changed()
        return said
    }

    /** True once the answer is there; until then asks for it off the main thread, and then calls [then] on the main thread. */
    fun load(then: () -> Unit = {}): Boolean {
        if (answer != null) return true
        Thread({ check(); Handler(Looper.getMainLooper()).post(then) }, "muse-status").start()
        return false
    }

    companion object {
        /** [function] of androidtv.natives. */
        fun fromPython(function: String): JSONObject {
            Startup.ensurePython(GadgetApplication.app)
            val status = Python.getInstance().getModule("androidtv.natives").callAttr(function)
            return JSONObject().put("ok", status.callAttr("get", "ok").toBoolean()).put("error", status.callAttr("get", "error").toString())
        }
    }
}
