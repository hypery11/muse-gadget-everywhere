package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.EditText

/** Shared visual kit: cards, buttons, status rows. One place so both
 *  screens stay in the same world. All dp scale with density; sp text
 *  stays readable on a 10-foot TV and a 6-inch phone alike. */
object Ui {

    fun Context.dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()

    /** Brand ink with API-24-safe color lookup (getColor(int) is 23+). */
    @Suppress("DEPRECATION")
    fun Context.brand(resId: Int): Int = resources.getColor(resId)

    fun card(context: Context): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.card)
            val pad = context.dp(20)
            setPadding(pad, context.dp(16), pad, context.dp(16))
        }
    }

    /** Two-tone brand title: [a] in ink, [b] in accent, joined as [TwoTone.join] says. */
    fun twoToneTitle(context: Context, a: String, b: String, sizeSp: Float): TextView {
        val title = SpannableString(TwoTone.join(a, b))
        title.setSpan(
            ForegroundColorSpan(context.brand(R.color.ink)),
            0, a.length, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        title.setSpan(
            ForegroundColorSpan(context.brand(R.color.accent)),
            TwoTone.accentStart(a, b), title.length, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return TextView(context).apply {
            text = title
            textSize = sizeSp
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            breakBetweenPhrases()
        }
    }

    /** A title or a button breaks between phrases, not inside a Japanese word such as 役目 (Android 13 and later). */
    fun TextView.breakBetweenPhrases() {
        if (android.os.Build.VERSION.SDK_INT >= 33) lineBreakWordStyle = android.graphics.text.LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE
    }

    fun sectionTitle(context: Context, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = 16f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(context.brand(R.color.ink))
            setPadding(0, context.dp(20), 0, context.dp(8))
            accessibilityHeadingCompat()
        }
    }

    private fun buttonBase(context: Context, text: String, primary: Boolean): Button {
        return Button(context).apply {
            this.text = text
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isAllCaps = false
            minHeight = context.dp(52)
            minimumWidth = 0
            val padH = context.dp(16)
            setPadding(padH, 0, padH, 0)
            setBackgroundResource(
                if (primary) R.drawable.btn_primary else R.drawable.btn_secondary,
            )
            setTextColor(
                context.brand(if (primary) R.color.accent_ink else R.color.ink),
            )
            maxLines = 2
            breakBetweenPhrases()
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) }
        }
    }

    fun primaryButton(context: Context, text: String): Button =
        buttonBase(context, text, true)

    fun secondaryButton(context: Context, text: String): Button =
        buttonBase(context, text, false)

    fun View.accessibilityHeadingCompat() {
        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }

    /**
     * A text box, with [type] as its input type. One that is not [multiline] takes no line breaks and Enter moves on; yet a
     * hint or an entry too long for its width goes on to more lines instead of running off the edge. Setting an input type
     * afterwards would make it scroll sideways again, hence [type] here.
     */
    fun field(context: Context, label: String, multiline: Boolean = false, type: Int? = null): EditText = EditText(context).apply {
        contentDescription = label
        hint = label
        textSize = 16f
        setTextColor(context.brand(R.color.ink))
        setHintTextColor(context.brand(R.color.ink_dim))
        setBackgroundResource(R.drawable.btn_secondary)
        minHeight = context.dp(52)
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        isSingleLine = !multiline
        if (type != null) inputType = type
        if (multiline) { minLines = 2; maxLines = 5; gravity = Gravity.TOP }
        else { setHorizontallyScrolling(false); maxLines = 3 }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) }
    }

    /** Narrow windows and enlarged text stack actions instead of clipping labels. */
    fun actions(context: Context, vararg buttons: Button): LinearLayout = LinearLayout(context).apply {
        buttons.forEach { addView(it) }
        arrange(this, buttons.asList())
    }

    /** Lays out a row of [actions] for [buttons], the ones that show; the others take no room. */
    fun arrange(row: LinearLayout, buttons: List<Button>) {
        val context = row.context
        val largest = buttons.maxOfOrNull { it.paint.measureText(it.text.toString()) + context.dp(32) } ?: 0f
        val needed = largest * buttons.size + context.dp(8 * (buttons.size - 1))
        val horizontal = needed <= context.dp(context.resources.configuration.screenWidthDp - 80) &&
            context.resources.configuration.fontScale <= 1.2f
        row.orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        // Where a label takes two lines beside one of one line, lining up their text would push a button down out of the row.
        // Side by side, the buttons are as tall as the tallest instead.
        row.isBaselineAligned = false
        buttons.forEachIndexed { index, button ->
            button.layoutParams = LinearLayout.LayoutParams(if (horizontal) 0 else -1, if (horizontal) -1 else -2, if (horizontal) 1f else 0f).apply {
                topMargin = context.dp(8)
                if (horizontal && index > 0) marginStart = context.dp(8)
            }
        }
    }

    /** Small status dot (8dp circle) tinted to [color]. */
    fun dot(context: Context, color: Int): View {
        val size = context.dp(9)
        return View(context).apply {
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginEnd = context.dp(10)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
        }
    }

    /** One `label … value` row. Returns the row and the value view so
     *  callers can update the value after async work. Null [tone] hides
     *  the dot (plain info rows shouldn't strobe). */
    fun statusRow(
        context: Context,
        label: String,
        value: String,
        tone: Int? = null,
    ): Pair<LinearLayout, TextView> {
        lateinit var valueView: TextView
        val row = StatusRow(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(5), 0, context.dp(5))
            if (tone != null) addView(dot(context, tone))
            addView(
                TextView(context).apply {
                    text = label
                    textSize = 15f
                    setTextColor(context.brand(R.color.ink_dim))
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                    )
                },
            )
            valueView = TextView(context).apply {
                text = value
                textSize = 15f
                typeface = Typeface.MONOSPACE
                setTextColor(context.brand(R.color.ink))
                gravity = Gravity.END
            }
            addView(valueView)
        }
        return row to valueView
    }

    fun monoBlock(context: Context): TextView {
        return TextView(context).apply {
            typeface = Typeface.MONOSPACE
            textSize = 13.5f
            setTextColor(context.brand(R.color.ink))
            setLineSpacing(context.dp(3).toFloat(), 1f)
        }
    }

    fun bodyText(context: Context, sizeSp: Float = 17f): TextView {
        return TextView(context).apply {
            textSize = sizeSp
            setTextColor(context.brand(R.color.ink))
            setLineSpacing(context.dp(4).toFloat(), 1f)
        }
    }

    /**
     * Screen frame: a scrollable, edge-safe column capped at 620dp and
     * centered — full-bleed on phones, a composed column on a 1080p TV.
     * Returns the ScrollView (for setContentView) and the content column.
     */
    fun screenFrame(context: Context, view: android.widget.ScrollView = android.widget.ScrollView(context)): Pair<android.widget.ScrollView, LinearLayout> {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // 920dp sounds narrow until a 320dpi TV turns it into 1840px.
            // 620dp ≈ 1240px on TV, full-bleed on phones either way.
            val maxW = context.dp(680)
            val screenW = context.dp(context.resources.configuration.screenWidthDp)
            val w = Math.min(screenW - context.dp(40), maxW)
            layoutParams = LinearLayout.LayoutParams(
                w, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.CENTER_HORIZONTAL }
            setPadding(0, context.dp(26), 0, context.dp(26))
        }
        val center = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            // Android 15 edge-to-edge draws under the status bar; consume
            // the inset as padding on every API level instead.
            fitsSystemWindows = true
            addView(content)
        }
        val scroll = view.apply {
            setBackgroundColor(context.brand(R.color.bg))
            addView(center)
            // While a long text is scrolled with a remote the page has the focus. Android would light up all of it.
            if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
        }
        // Short screens (pair) sit centered instead of hugging the top;
        // tall screens that scroll keep their top anchor untouched.
        scroll.viewTreeObserver.addOnGlobalLayoutListener(
            object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    scroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    val spare = scroll.height - center.height
                    if (spare > 0) {
                        val pad = spare / 2
                        center.setPadding(0, pad, 0, pad)
                    }
                    // With a remote the page opens with the focus on itself and nothing to press, unless the screen chose a place.
                    val focused = scroll.rootView.findFocus()
                    if (!scroll.isInTouchMode && (focused == null || focused === scroll)) center.requestFocus()
                }
            },
        )
        return scroll to content
    }

    /** App `versionName (versionCode)` for footers. Never throws. */
    fun appVersion(context: Context): String {
        return try {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.versionName} (${info.versionCode})"
        } catch (_: Exception) {
            "?"
        }
    }
}

/**
 * A `label … value` row in which a long value, such as the model name of some devices, goes on to another line instead of
 * squeezing the label to nothing. The value has the room the label leaves on one line, at least three fifths of the width,
 * or more for a word that would not fit, but never more than four fifths.
 */
private class StatusRow(context: Context) : LinearLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val value = getChildAt(childCount - 1) as? TextView
        if (value != null && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            var others = 0
            for (i in 0 until childCount - 1) {
                val child = getChildAt(i); val params = child.layoutParams as MarginLayoutParams
                others += params.leftMargin + params.rightMargin +
                    if (child is TextView) child.paint.measureText(child.text.toString()).toInt() + child.paddingLeft + child.paddingRight + 1
                    else maxOf(params.width, 0)
            }
            val word = value.text.split(' ', '\n').maxOfOrNull { value.paint.measureText(it) } ?: 0f
            val most = minOf(maxOf(width * 3 / 5, width - others, word.toInt() + 1 + value.paddingLeft + value.paddingRight), width * 4 / 5)
            if (value.maxWidth != most) value.maxWidth = most
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
