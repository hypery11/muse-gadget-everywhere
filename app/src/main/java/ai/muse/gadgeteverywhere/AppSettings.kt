package ai.muse.gadgeteverywhere

import android.content.Context
import org.json.JSONObject

/** Private local settings. Only the settings screen can enable trusted actions. */
object AppSettings {
    fun read(context: Context): JSONObject = JSONObject(
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("json", "{}") ?: "{}",
    )
    /** Whether both mean the same: a switch that is off and a field that is empty are often not there at all. */
    fun same(a: JSONObject, b: JSONObject): Boolean = given(a) == given(b)

    private fun given(value: JSONObject): Map<String, Any> =
        value.keys().asSequence().associateWith { value.get(it) }.filterValues { it != false && it != "" }

    fun write(context: Context, value: JSONObject) {
        check(context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putString("json", value.toString()).commit()) { "Could not save settings" }
    }
}
