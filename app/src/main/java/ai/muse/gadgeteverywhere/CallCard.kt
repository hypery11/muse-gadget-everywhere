package ai.muse.gadgeteverywhere

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject

/**
 * Muse's card inside a TV's call screen: on a screen of its own it would cover that one, and the call ends with its screen.
 * It covers [under], what the call screen shows otherwise, so a sign above it says that the microphone is on. What is under it
 * goes on, the picture of a video call too, but neither the focus nor a screen reader gets there. Main thread only.
 */
internal class CallCard(private val screen: CallActivity, private val root: FrameLayout, private val under: ViewGroup) {
    private var panel: CardPanel? = null
    private var layer: View? = null
    private var sign: View? = null

    val isUp: Boolean get() = panel != null
    /** What Muse asked for, so that a rebuilt call screen can show it again. */
    val request: JSONObject? get() = panel?.request
    /** False until the card has its place: a short one is centred only after its first layout, and must not be drawn before. */
    val isPlaced: Boolean get() = layer?.isLayoutRequested != true

    /** Shows [request] in the place of the card before it. Without the service there is nobody to show it for. */
    fun show(request: JSONObject) {
        val bridge = DeviceBridge.current ?: return
        remove()
        bridge.museScreen.get()?.closeMuseScreen()   // one that was on before Hey Muse opened the call screen over it
        val card = CardPanel(screen, request, screen) { screen.closeMuseScreen() }
        val onCall = WakeBadge.sign(screen, screen.getString(R.string.notif_in_call)).apply { tag = "call_card_sign" }
        val cover = LinearLayout(screen).apply {
            tag = "call_card"
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(screen.getColor(R.color.bg))
            // Above the card and not over it, where it would hide the end of a long title.
            addView(onCall, LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.END
                topMargin = screen.dp(WakeBadge.TOP_DP); marginEnd = screen.dp(WakeBadge.END_DP)
            })
            addView(card.root, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        panel = card; layer = cover; sign = onCall
        showSign()
        under.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        under.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        root.addView(cover)
        root.requestApplyInsets()
        cover.requestFocus()   // now, and not only when Close asks for it: the next key must not reach Hang up
        card.open()
    }

    /** Called after every change of the call; a new one can begin under the card. The sign keeps its room, so that the card does not move. */
    fun showSign() { sign?.visibility = if (CallSession.isLive()) View.VISIBLE else View.INVISIBLE }

    fun close() {
        remove()
        under.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        under.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    /** The view goes too, because its buttons work for as long as it is there. */
    private fun remove() {
        panel?.release()
        layer?.let { root.removeView(it) }
        panel = null; layer = null; sign = null
    }
}
