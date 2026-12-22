package ai.muse.gadgeteverywhere

/** One line of the conversation. No Android types, so [HistoryMerge] can be tested on the JVM. */
class ChatLine(val mine: Boolean, var text: String, var pending: Boolean = false, var failed: Boolean = false, val seq: Long = 0) {
    /** The text of each assistant message shown here, by message id, in arrival order; a turn can have several. */
    val parts = LinkedHashMap<String, String>()
    /** Set once the send's result supplied the final text; later events for these messages change nothing. */
    var sealed = false
    /** What the user typed for a line of their own (the shown text may add "(with photo)"); empty when there is none. */
    var raw = ""
    /** Made from a history answer; a later history answer replaces it, it is never "newer" than a request. */
    var historic = false
    /** The message id of a history row, when the Muse gave one. */
    var id: String? = null
    /**
     * The message_id the Muse acknowledged a sent message with (see [ChatClient.acknowledgedId]); null until the send's
     * result, or when it gave none. The acknowledgement's reply_to_message_id names an older message and is never kept.
     */
    var ack: String? = null
}

/**
 * What the screen shows for a line. A photo sent without text carries the English [forMuse] as its message, which the
 * user's own line shows as [shown]; the line's text and [ChatLine.raw] keep the English, which [HistoryMerge] matches on.
 */
fun ChatLine.shownText(forMuse: String, shown: String): String = if (mine && raw.trim() == forMuse) text.replace(forMuse, shown) else text

/**
 * Merging a history snapshot with the lines the page made since the request (live events, sends). The snapshot may be
 * older than the live lines, so the live lines win and the rows they already show are left out.
 *
 * One rule for which row is which message: when the live side (a message's id, a line's parts, a sent line's
 * acknowledgement) and the row both carry an id, only the ids are compared. Text is compared only for a row without an id,
 * or for a live line or message that has none.
 */
object HistoryMerge {
    /** The lines made after the request was sent: not history lines (an earlier answer's rows are replaced, never kept). */
    fun newerThan(lines: List<ChatLine>, asked: Long): List<ChatLine> = lines.filter { !it.historic && it.seq > asked }

    /** Rows, then the newer lines, with the rows the newer lines already show removed. */
    fun merge(snapshot: List<ChatLine>, newer: List<ChatLine>): List<ChatLine> {
        val rows = snapshot.toMutableList()
        dropCovered(rows, newer)
        return rows + newer
    }

    /**
     * Per live line, newest row first. A reply line with parts is matched by their ids; a part no row has by id may still
     * match a row without an id by exact text (the whole text first). A reply line without ids is matched by exact text
     * against any row, at most one row per message. A sent line is matched by the id the Muse acknowledged it with; else
     * by its text, against rows without an id once it has an acknowledgement. A pending send has none yet: its own row is
     * the LAST user row of the snapshot (an older identical question is a different message and stays), and the assistant
     * rows after it are that turn's reply, on its way to the pending line, so they go too.
     */
    private fun dropCovered(rows: MutableList<ChatLine>, newer: List<ChatLine>) {
        var floor = 0
        for ((n, line) in newer.withIndex()) {
            if (line.mine) {
                // The message's own id, and the newest row with it.
                val byAck = line.ack?.let { id -> rows.indexOfLast { it.mine && it.id == id } } ?: -1
                if (byAck >= 0) { rows.removeAt(byAck); floor = minOf(byAck, rows.size); continue }
                if (line.raw.isBlank()) continue
                // With an acknowledgement, a row with an id is another message.
                val textMay = { row: ChatLine -> line.ack == null || row.id == null }
                if (newer.getOrNull(n + 1)?.pending == true) {
                    val at = rows.indexOfLast { it.mine }
                    if (at >= 0 && textMay(rows[at]) && rows[at].text.trim() == line.raw.trim()) { rows.subList(at, rows.size).clear(); floor = at }
                } else {
                    val at = rows.indexOfLast { it.mine && textMay(it) && it.text.trim() == line.raw.trim() }
                    if (at >= 0) { rows.removeAt(at); floor = minOf(at, rows.size) }
                }
            } else if (!line.pending && !line.failed && line.text.isNotBlank()) {
                // Parts the history has by id are done; the others are matched by text to rows without an id, and a line
                // with no ids by text to any row.
                val hasIds = line.parts.isNotEmpty()
                val left = ArrayList<String>()
                var byId = 0
                for ((id, text) in line.parts) {
                    if (rows.removeAll { !it.mine && it.id == id }) byId++ else left.add(text.trim())
                }
                if (hasIds && left.isEmpty()) continue
                val whole = line.text.trim()
                val window = { maxOf(floor, rows.size - 6) }
                fun removeOne(part: String): Boolean {
                    val at = rows.indexOfLast { !it.mine && (!hasIds || it.id == null) && it.text.trim() == part }
                    if (at < 0 || at < window()) return false
                    rows.removeAt(at); return true
                }
                if (byId == 0 && removeOne(whole)) continue
                if (!hasIds && removeRun(rows, whole, window())) continue
                val pieces = if (line.parts.isNotEmpty()) left else whole.split("\n\n").map { it.trim() }
                for (part in pieces) if (part.isNotEmpty()) removeOne(part)
            }
        }
    }

    /**
     * A turn of several messages shown as one line (joined by a blank line) that carries no ids: the newest run of rows
     * that make that text, as [dropCovered] takes the newest row.
     */
    private fun removeRun(rows: MutableList<ChatLine>, whole: String, from: Int): Boolean {
        for (i in rows.size - 1 downTo maxOf(from, 0)) {
            var joined = ""
            for (j in i until rows.size) {
                if (rows[j].mine) break
                joined = if (j == i) rows[j].text.trim() else joined + "\n\n" + rows[j].text.trim()
                if (j > i && joined == whole) { rows.subList(i, j + 1).clear(); return true }
                if (joined.length >= whole.length) break
            }
        }
        return false
    }

    /**
     * The history line a live message is, if there is one: by id when a row has it, else by exact text among the rows
     * without an id (a live message always has one, so a row with another id is another message). [consumed] rows are
     * taken by an earlier message, except that an id match is always the same message.
     */
    fun matchReply(rows: List<ChatLine>, consumed: Set<ChatLine>, id: String, text: String): ChatLine? =
        rows.firstOrNull { !it.mine && it.id == id }
            ?: rows.firstOrNull { !it.mine && it.id == null && it !in consumed && it.text.trim() == text.trim() }

    /** A user message from elsewhere that the history already shows: it has no id live, so any row may match by text. */
    fun matchUser(rows: List<ChatLine>, consumed: Set<ChatLine>, text: String): ChatLine? =
        rows.firstOrNull { it.mine && it !in consumed && it.text.trim() == text.trim() }
}
