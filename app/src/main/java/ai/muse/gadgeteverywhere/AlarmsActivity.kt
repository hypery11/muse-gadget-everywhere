package ai.muse.gadgeteverywhere

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.text.format.DateUtils
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp

/** The alarms and timers on this device, whoever set them. Works without the service and without Muse. */
class AlarmsActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var line: TextView
    private lateinit var name: EditText
    private var deletes = emptyList<View>()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val (scroll, content) = Ui.screenFrame(this)
        content.addView(Ui.twoToneTitle(this, getString(R.string.alarms_title), "", 28f).apply { Ui.run { accessibilityHeadingCompat() } })
        content.addView(Ui.bodyText(this, 15f).apply { text = getString(R.string.alarms_help); setTextColor(getColor(R.color.ink_dim)); setPadding(0, dp(6), 0, dp(12)) })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "alarms_list" }
        content.addView(list)
        line = Ui.bodyText(this, 15f).apply { tag = "alarms_line"; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        content.addView(line)
        fun field(label: Int, kind: Int, name: String): EditText {
            val edit = Ui.field(this, getString(label), type = kind).apply { tag = name; id = View.generateViewId() }
            content.addView(Ui.bodyText(this, 14f).apply { setText(label); labelFor = edit.id; setPadding(0, dp(12), 0, 0) })
            content.addView(edit)
            return edit
        }
        name = field(R.string.alarms_label, InputType.TYPE_CLASS_TEXT, "alarms_label")
        content.addView(Ui.sectionTitle(this, getString(R.string.alarms_add)))
        val time = field(R.string.alarms_time, InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME, "alarms_time")
        val names = java.text.DateFormatSymbols.getInstance().shortWeekdays
        val days = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun").mapIndexed { index, day ->
            CheckBox(this).apply { text = names[(index + 1) % 7 + 1]; tag = "alarms_$day"; setTextColor(getColor(R.color.ink)); content.addView(this) } to day
        }
        content.addView(Ui.primaryButton(this, getString(R.string.alarms_add)).apply {
            tag = "alarms_add"
            setOnClickListener { attempt { Alarms.setAlarm(context, time.text.toString().trim(), days.filter { it.first.isChecked }.map { it.second }, name.text.toString()) } }
        })
        content.addView(Ui.sectionTitle(this, getString(R.string.alarms_timer)))
        val minutes = field(R.string.alarms_minutes, InputType.TYPE_CLASS_NUMBER, "alarms_minutes")
        content.addView(Ui.primaryButton(this, getString(R.string.alarms_timer)).apply {
            tag = "alarms_timer"
            setOnClickListener {
                val count = minutes.text.toString().toIntOrNull()?.takeIf { it in 1..Alarms.MAX_TIMER_S / 60 }
                if (count == null) line.setText(R.string.alarms_bad_minutes) else attempt { Alarms.setTimer(context, count * 60, name.text.toString()) }
            }
        })
        setContentView(scroll)
        // Not on the first Delete, where one press too many of the remote's OK key costs an alarm. By touch nothing needs the focus.
        scroll.post { if (!scroll.isInTouchMode) name.requestFocus() }
    }

    private fun attempt(set: () -> Alarm) {
        line.text = try { getString(R.string.alarms_set, whenIt(set())) }
        // Only this app's own checks: a wrong time, a label that is too long, too many of them. In the screen's language.
        catch (e: IllegalArgumentException) { e.message?.let { ErrorText.translated(this, it) } }
        catch (_: IllegalStateException) { getString(R.string.settings_save_failed) }
        refresh()
    }

    private fun whenIt(alarm: Alarm): String = DateUtils.formatDateTime(this, alarm.at, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY)

    private fun onDays(days: Set<Int>): String {
        if (days.size == 7) return getString(R.string.alarms_every_day)
        val names = java.text.DateFormatSymbols.getInstance().shortWeekdays
        return days.sorted().joinToString(getString(R.string.alarms_day_separator)) { names[it % 7 + 1] }
    }

    private fun refresh() {
        val focused = deletes.indexOfFirst { it.isFocused }
        list.removeAllViews()
        for (alarm in Alarms.missed(this)) list.addView(Ui.bodyText(this, 15f).apply {
            tag = "alarms_missed"
            text = getString(R.string.alarms_missed, listOf(whenIt(alarm), alarm.label).filter { it.isNotEmpty() }.joinToString(" · "))
            setTextColor(getColor(R.color.ink_dim)); setPadding(0, 0, 0, dp(8))
        })
        val alarms = Alarms.all(this)
        if (alarms.isEmpty()) list.addView(Ui.bodyText(this).apply { setText(R.string.alarms_none) })
        deletes = alarms.map { alarm ->
            val title = alarm.label.ifEmpty { getString(if (alarm.isTimer) R.string.alarms_timer_name else R.string.alarm_title) }
            val card = Ui.card(this)
            card.addView(Ui.bodyText(this, 18f).apply { text = title })
            card.addView(Ui.bodyText(this, 14f).apply {
                text = if (alarm.days.isEmpty()) whenIt(alarm) else getString(R.string.alarms_repeats, whenIt(alarm), onDays(alarm.days))
                setTextColor(getColor(R.color.ink_dim))
            })
            val delete = Ui.secondaryButton(this, getString(R.string.alarms_delete)).apply {
                tag = "alarms_delete"
                contentDescription = getString(R.string.alarms_delete_one, title)
                setOnClickListener { Alarms.delete(context, alarm.id); refresh() }
            }
            card.addView(delete)
            list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            delete
        }
        // The button with the focus is gone now: go on at the same place.
        if (focused >= 0) (deletes.getOrNull(focused) ?: deletes.lastOrNull() ?: name).requestFocus()
    }

    override fun onResume() { super.onResume(); refresh() }

    override fun onStop() {
        if (!isChangingConfigurations) Alarms.missedSeen(this)   // they have been on the screen
        super.onStop()
    }
}
