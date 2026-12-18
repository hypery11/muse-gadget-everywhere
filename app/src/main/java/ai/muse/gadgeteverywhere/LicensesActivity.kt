package ai.muse.gadgeteverywhere

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * The app's own NOTICE, then the notices for the native libraries it ships. The text is about
 * 100 KB, so it is a list of short blocks, not one giant TextView: only the blocks on screen are
 * laid out, touch scrolls it, and the D-pad scrolls it because no row takes focus.
 */
class LicensesActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val blocks = ArrayList<String>()
        for (name in SOURCES) {
            val text = try {
                assets.open(name).use { it.readBytes().toString(Charsets.UTF_8) }
            } catch (_: Exception) {
                getString(R.string.licenses_missing)
            }
            blocks.addAll(blocksOf(text))
            blocks.add("\n")
        }

        fun dp(n: Int) = Ui.run { this@LicensesActivity.dp(n) }
        val list = ListView(this).apply {
            tag = "licenses_list"
            divider = null
            setSelector(android.R.color.transparent)
            isVerticalScrollBarEnabled = true
            setBackgroundColor(getColor(R.color.bg))
            // The same centered column as the other screens: full width on a phone, 680dp on a TV.
            val side = Math.max(dp(20), (dp(resources.configuration.screenWidthDp) - dp(680)) / 2)
            clipToPadding = false
            setPadding(side, dp(26), side, dp(26))
            addHeaderView(LinearLayout(this@LicensesActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(Ui.twoToneTitle(this@LicensesActivity, getString(R.string.licenses_title_a), getString(R.string.licenses_title_b), 28f))
                addView(Ui.bodyText(this@LicensesActivity).apply {
                    text = getString(R.string.licenses_help)
                    setPadding(0, 0, 0, dp(16))
                })
            }, null, false)
            adapter = BlockAdapter(blocks)
        }
        // The frame takes the system-bar insets, so the list keeps its own padding.
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(getColor(R.color.bg))
            addView(list, ViewGroup.LayoutParams(-1, -1))
        })
        list.requestFocus()
    }

    private class BlockAdapter(private val blocks: List<String>) : BaseAdapter() {
        override fun getCount() = blocks.size
        override fun getItem(position: Int) = blocks[position]
        override fun getItemId(position: Int) = position.toLong()
        // Rows are read-only: none can be selected, so the D-pad scrolls the list itself.
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = false

        override fun getView(position: Int, reuse: View?, parent: ViewGroup): View {
            val view = (reuse as? TextView) ?: Ui.monoBlock(parent.context).apply {
                textSize = 13f
                typeface = Typeface.MONOSPACE
            }
            view.text = blocks[position]
            return view
        }
    }

    companion object {
        /** Assets, in reading order: the project's notice, then the native libraries'. */
        val SOURCES = listOf("licenses/NOTICE", "licenses/THIRD_PARTY_NOTICES.txt")
        private const val BLOCK_LINES = 10

        /** Short blocks (about one screen at most), so a D-pad step never skips text. */
        fun blocksOf(text: String): List<String> =
            text.trimEnd().lines().chunked(BLOCK_LINES).map { it.joinToString("\n") }
    }
}
