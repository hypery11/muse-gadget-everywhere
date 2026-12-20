package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp

/**
 * Muse is calling: why, Answer and Decline. It can come up under a finger or a remote that is busy with something else, and
 * Answer opens the microphone. So a press counts only once the screen has been there for a moment, and Decline has the focus.
 */
class IncomingCallActivity : Activity() {
    private lateinit var reason: TextView
    private var seenAt = 0L
    private val observer: () -> Unit = { if (IncomingCall.ringing == null && !isFinishing) finish() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val (scroll, content) = Ui.screenFrame(this)
        content.addView(Ui.twoToneTitle(this, getString(R.string.incoming_title), "", 34f).apply { Ui.run { accessibilityHeadingCompat() } })
        reason = Ui.bodyText(this, 24f).apply { tag = "incoming_reason"; setPadding(0, dp(16), 0, dp(8)); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        content.addView(reason)
        content.addView(Ui.bodyText(this, 15f).apply { setText(R.string.incoming_help); setTextColor(getColor(R.color.ink_dim)); setPadding(0, 0, 0, dp(16)) })
        val answer = Ui.primaryButton(this, getString(R.string.incoming_answer)).apply {
            tag = "incoming_answer"
            filterTouchesWhenObscured = true   // another app's window over it must not borrow the press
            setOnClickListener { if (settled()) IncomingCall.answer() }
        }
        val decline = Ui.secondaryButton(this, getString(R.string.incoming_decline)).apply { tag = "incoming_decline"; setOnClickListener { if (settled()) IncomingCall.decline() } }
        content.addView(Ui.actions(this, answer, decline))
        content.gravity = Gravity.CENTER_VERTICAL
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= 26) decline.isFocusedByDefault = true
        decline.requestFocus()
    }

    private fun settled() = seenAt != 0L && SystemClock.elapsedRealtime() - seenAt >= settleMs

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && seenAt == 0L) seenAt = SystemClock.elapsedRealtime()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        seenAt = if (hasWindowFocus()) SystemClock.elapsedRealtime() else 0L   // another call on a screen that was still there
    }

    override fun onStart() { super.onStart(); IncomingCall.observe(observer) }

    /** In front, so Android lets the call have the microphone: here a press on the notification's Answer takes effect. */
    override fun onResume() {
        super.onResume()
        val request = IncomingCall.ringing ?: return finish()
        val locked = (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isDeviceLocked
        reason.text = if (locked) getString(R.string.incoming_locked) else request.reason
        if (intent.action == ANSWER && intent.getStringExtra(KEY) == request.key) IncomingCall.answer()
    }

    /** A phone goes on ringing with its notification. A TV has none, so leaving the screen is an answer too; a screen that is finishing has had its own. */
    override fun onStop() {
        IncomingCall.unobserve(observer)
        if (!isChangingConfigurations && !isFinishing && Hardware.isTv(this)) IncomingCall.decline()
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { IncomingCall.decline() }

    companion object {
        internal const val ANSWER = "ai.muse.gadgeteverywhere.action.ANSWER"
        internal const val KEY = "key"
        @Volatile internal var settleMs = 1000L

        fun intent(context: Context): Intent = Intent(context, IncomingCallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    }
}
