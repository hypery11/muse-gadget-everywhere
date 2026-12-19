package ai.muse.gadgeteverywhere

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp

/** The sign a TV shows, above everything else, while Hey Muse listens: a TV shows no notifications. Main thread only. */
@SuppressLint("StaticFieldLeak")   // the view is made with the application context
object WakeBadge {
    /** From the edges of the screen, which a TV may cut off. */
    internal const val TOP_DP = 27
    internal const val END_DP = 48

    internal var view: View? = null; private set

    /** Shows or removes the sign. False when the system does not let it be shown. */
    fun show(context: Context, on: Boolean): Boolean {
        if (on == (view != null)) return true
        val windows = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (!on) {
            try { windows.removeViewImmediate(view) } catch (_: IllegalArgumentException) { }   // the system already removed it
            view = null
            return true
        }
        if (!Settings.canDrawOverlays(context)) return false
        val sign = sign(context, context.getString(R.string.wake_listening))
        return try { windows.addView(sign, place(context)); view = sign; true } catch (_: RuntimeException) { false }
    }

    /** Also the one on Muse's card during a call ([CallCard]), so that the microphone's signs look the same. */
    internal fun sign(context: Context, text: String): TextView = Ui.bodyText(context, 14f).apply {
        this.text = text
        setBackgroundResource(R.drawable.card)
        setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
        val size = context.dp(9)
        val dot = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(context.getColor(R.color.ok)); setBounds(0, 0, size, size) }
        setCompoundDrawablesRelative(dot, null, null, null)
        compoundDrawablePadding = context.dp(10)
    }

    /** The top corner. It takes neither the focus nor clicks. */
    @Suppress("DEPRECATION")
    private fun place(context: Context) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.END; x = context.dp(END_DP); y = context.dp(TOP_DP) }
}
