package ai.muse.gadgeteverywhere

import android.content.Context

/** The home screen asks for a device report once, after the first connection to Muse. */
object ReportInvite {
    /** With nothing stored it is [WAITING], so people who update are asked once too. */
    enum class State { WAITING, SHOWING, DONE }

    /** [event] is "connected", "dismissed" or "reported". */
    fun next(state: State, event: String): State = when {
        state == State.WAITING && event == "connected" -> State.SHOWING
        state == State.SHOWING && (event == "dismissed" || event == "reported") -> State.DONE
        else -> state
    }

    fun state(context: Context): State {
        val stored = prefs(context).getString("state", null)
        return State.values().firstOrNull { it.name == stored } ?: State.WAITING
    }

    fun connectedSeen(context: Context) = on(context, "connected")
    fun dismiss(context: Context) = on(context, "dismissed")
    fun reported(context: Context) = on(context, "reported")

    private fun prefs(context: Context) = context.getSharedPreferences("report_invite", Context.MODE_PRIVATE)

    private fun on(context: Context, event: String) {
        val now = state(context)
        val then = next(now, event)
        if (then != now) prefs(context).edit().putString("state", then.name).apply()
    }
}
