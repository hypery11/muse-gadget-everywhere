package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.TextClock
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp

/** What rings, over the lock screen: Stop and Snooze. Going away from it any other way is a snooze, so that nothing is lost by a wrong key. */
class AlarmActivity : Activity() {
    private lateinit var label: TextView
    private lateinit var stop: Button
    private var seen = false
    private val observer: () -> Unit = { refresh() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Build.VERSION.SDK_INT < 27) @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val (scroll, content) = Ui.screenFrame(this)
        content.addView(TextClock(this).apply {
            textSize = 64f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.ink))
        })
        label = Ui.bodyText(this, 26f).apply { tag = "alarm_label"; gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(20)) }
        content.addView(label)
        stop = Ui.primaryButton(this, getString(R.string.alarm_stop)).apply { tag = "alarm_stop"; setOnClickListener { Ringer.stop() } }
        val snooze = Ui.secondaryButton(this, getString(R.string.alarm_snooze)).apply { tag = "alarm_snooze"; setOnClickListener { Ringer.snooze() } }
        content.addView(stop)
        content.addView(snooze)
        setContentView(scroll)
        // Asking for the focus before there is a window is refused on a phone, even one that has a keyboard.
        if (Build.VERSION.SDK_INT >= 26) stop.isFocusedByDefault = true
        stop.requestFocus()
    }

    private fun refresh() {
        if (Ringer.ringing.isEmpty()) { if (!isFinishing) finish(); return }
        label.text = Ringer.label.ifEmpty { getString(R.string.alarm_title) }
    }

    override fun onStart() { super.onStart(); Ringer.observe(observer); refresh() }

    /**
     * A phone keeps its notification. A TV has none, so what rings there must not outlive its screen. One that is finishing has
     * had its answer, and stops late: what rings by then is the next alarm. One that nobody has seen yet stops when it wakes the
     * display, and comes back.
     */
    override fun onStop() {
        Ringer.unobserve(observer)
        if (!isChangingConfigurations && !isFinishing && seen && Hardware.isTv(this)) Ringer.snooze()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) seen = true
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { Ringer.snooze() }

    companion object {
        fun intent(context: Context): Intent = Intent(context, AlarmActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    }
}
