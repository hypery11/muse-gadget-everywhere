package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** The snapshot + live lines merge, with no Android: every scenario the reviews found, as lines of "U:" / "A:" text. */
class HistoryMergeTest {
    private var seq = 0L
    private fun row(mine: Boolean, text: String, id: String? = null) = ChatLine(mine, text, seq = ++seq).also { it.raw = text; it.historic = true; it.id = id }
    private fun u(text: String, id: String? = null) = row(true, text, id)
    private fun a(text: String, id: String? = null) = row(false, text, id)
    private fun sent(text: String, ack: String? = null) = ChatLine(true, text, seq = ++seq).also { it.raw = text; it.ack = ack }
    private fun reply(text: String, vararg parts: Pair<String, String>) = ChatLine(false, text, seq = ++seq).also { l -> parts.forEach { l.parts[it.first] = it.second } }
    private fun pending() = ChatLine(false, "Muse is answering…", pending = true, seq = ++seq)
    private fun shown(lines: List<ChatLine>) = lines.map { (if (it.mine) "U:" else "A:") + it.text }
    private fun merged(rows: List<ChatLine>, vararg newer: ChatLine) = shown(HistoryMerge.merge(rows, newer.toList()))

    @Test fun aSentTurnShowsOnce() {
        assertEquals(listOf("U:old", "A:old a", "U:q", "A:r"),
            merged(listOf(u("old"), a("old a"), u("q"), a("r")), sent("q"), reply("r")))
    }

    @Test fun twoOlderDoneRepliesAndAReplyThatClosesTheTurn() {
        val rows = listOf(u("lights on"), a("Done."), u("lights off"), a("Done."), u("[gadget test] x"), a("Done."))
        assertEquals(listOf("U:lights on", "A:Done.", "U:lights off", "A:Done.", "U:[gadget test] x", "A:Done."),
            merged(rows, sent("[gadget test] x"), reply("Done.")))
    }

    @Test fun aLiveReplyWithNoSentRowCoversOneOlderRowOnly() {
        val rows = listOf(u("a"), a("Done."), u("b"), a("Done."))
        val out = merged(rows, reply("Done.", "r-live" to "Done."))
        assertEquals(2, out.count { it == "A:Done." })
        assertEquals(listOf("U:a", "A:Done.", "U:b", "A:Done."), out)
    }

    @Test fun aPendingSendDoesNotMatchAnOlderIdenticalQuestion() {
        val rows = listOf(u("lights on"), a("A"), u("other"), a("A2"))
        assertEquals(listOf("U:lights on", "A:A", "U:other", "A:A2", "U:lights on", "A:Muse is answering…"),
            merged(rows, sent("lights on"), pending()))
    }

    @Test fun aPendingSendKeepsTheWholeSnapshotWhenItsQuestionIsNotTheLastOne() {
        val rows = listOf(u("lights on"), a("Done."), u("what's the weather"), a("Sunny, 21C"), u("remind me at 5"), a("Reminder set for 5 pm"))
        assertEquals(shown(rows) + listOf("U:lights on", "A:Muse is answering…"), merged(rows, sent("lights on"), pending()))
    }

    @Test fun aPendingSendDropsItsOwnRowAndTheReplyAfterIt() {
        val rows = listOf(u("older"), a("early reply to older"), u("pending q"), a("early reply"))
        assertEquals(listOf("U:older", "A:early reply to older", "U:pending q", "A:Muse is answering…"),
            merged(rows, sent("pending q"), pending()))
    }

    @Test fun twoTurnsMadeDuringOneSlowFetch() {
        val rows = listOf(u("old"), a("old a"), u("q1"), a("r1"), u("q2"))
        assertEquals(listOf("U:old", "A:old a", "U:q1", "A:r1", "U:q2", "A:Muse is answering…"),
            merged(rows, sent("q1"), reply("r1", "s1" to "r1"), sent("q2"), pending()))
    }

    @Test fun aMessageFromElsewhereAfterTheSentQuestionIsKeptOnce() {
        val rows = listOf(u("old"), a("old a"), u("q"), a("r"), u("from phone"))
        assertEquals(listOf("U:old", "A:old a", "U:from phone", "U:q", "A:r"),
            merged(rows, sent("q"), reply("r", "s1" to "r")))
    }

    @Test fun aReplyFromTheSendResultOnlyDedupesAgainstRowsWithIds() {
        val rows = listOf(u("old", "m1"), a("old answer", "m2"), u("q", "m3"), a("the answer", "m4"))
        assertEquals(listOf("U:old", "A:old answer", "U:q", "A:the answer"), merged(rows, sent("q"), reply("the answer")))
    }

    @Test fun theAcknowledgedIdFindsTheSentRowEvenAmongOlderIdenticalOnes() {
        val rows = listOf(u("q", "m0"), a("a0", "m1"), u("q", "m3"), a("a3", "m4"))
        assertEquals(listOf("U:q", "A:a0", "U:q", "A:a3"), merged(rows, sent("q", ack = "m3"), reply("a3", "m4" to "a3")))
        assertEquals(listOf("m0", "m1"), HistoryMerge.merge(rows, listOf(sent("q", ack = "m3"), reply("a3", "m4" to "a3"))).filter { it.historic }.map { it.id })
    }

    @Test fun theSentMessagesOwnIdWinsOverTheIdItRepliesTo() {
        // The acknowledgement names the new message (message_id) and an older one it follows up (reply_to_message_id, not
        // kept). The older row is another message and stays; the sent message's own row is the one it replaces.
        val line = sent("again please", ack = "m9")
        val rows = listOf(u("the first question", "m1"), a("first answer", "a1"), u("again please", "m9"))
        assertEquals(listOf("U:the first question", "A:first answer", "U:again please"), merged(rows, line))
    }

    @Test fun aLineWithoutAnAckKeepsTheOlderRowAndOnlyItsOwnIdTakesItsRow() {
        val rows = listOf(u("the first question", "m1"), a("first answer", "a1"), u("again please", "m9"))
        // No ack (as when the result had no message_id): no row is taken by id. That acknowledgedId never reads reply_to is
        // tested on a device (ParityDeviceTest.ackPrefersOwnMessageIdAndNeverMatchesByReplyToAlone).
        val out = HistoryMerge.merge(rows, listOf(sent("again please")))
        assertEquals("m1 stays: it is the older message", listOf("m1", "a1"), out.filter { it.historic }.map { it.id }.take(2))
        // With its own id, the row of that id goes and the older one stays.
        assertEquals(listOf("U:the first question", "A:first answer", "U:again please"),
            merged(rows, sent("again please", ack = "m9")))
    }

    @Test fun aReleasedHeldLineKeepsItsIdSoItMatchesTheRowById() {
        val rows = listOf(u("x", "m1"), a("late message", "m9"))
        assertEquals(listOf("U:x", "A:late message"), merged(rows, reply("late message", "m9" to "late message")))
    }

    @Test fun withoutIdsAPartialStreamedThenSealedByTheResultStillMatchesTheWholeText() {
        val rows = listOf(u("q"), a("Hello world"))
        assertEquals(listOf("U:q", "A:Hello world"), merged(rows, sent("q"), reply("Hello world", "r1" to "Hel")))
    }

    @Test fun anIdMatchLeavesTheLiveWordingNotTheStoredOne() {
        val rows = listOf(u("q"), a("stored wording", "m1"))
        assertEquals(listOf("U:q", "A:live wording"), merged(rows, reply("live wording", "m1" to "live wording")))
    }

    @Test fun aTurnOfSeveralMessagesShownAsOneLineCoversTheRunOfRows() {
        val rows = listOf(u("q"), a("A1\n\nA2"), a("B"))
        assertEquals(listOf("U:q", "A:A1\n\nA2\n\nB"), merged(rows, sent("q"), reply("A1\n\nA2\n\nB")))
    }

    @Test fun aVoiceNoteLineMatchesOnlyByItsAcknowledgedId() {
        val rows = listOf(u("old"), a("old a"), u("what the recording said", "m7"), a("reply", "m8"))
        val voice = ChatLine(true, "(voice note, 3 s)", seq = ++seq)   // no raw text
        assertEquals(listOf("U:old", "A:old a", "U:what the recording said", "A:reply", "U:(voice note, 3 s)"), merged(rows, voice))
        voice.ack = "m7"
        // As ChatModel always has it: the waiting line after the note, holding the result's reply (streamed or not).
        assertEquals(listOf("U:old", "A:old a", "U:(voice note, 3 s)", "A:reply"), merged(rows, voice, reply("reply", "m8" to "reply")))
        assertEquals(listOf("U:old", "A:old a", "U:(voice note, 3 s)", "A:reply"), merged(rows, voice, reply("reply")))
    }

    private fun doneRowsWithIds() = listOf(u("lights on", "u1"), a("Done.", "a1"), u("lights off", "u2"), a("Done.", "a2"))

    @Test fun aLiveMessageWithAnIdIsNeverTheRowOfAnotherId() {
        assertNull("both have ids and they differ: another message", HistoryMerge.matchReply(doneRowsWithIds(), emptySet(), "a9", "Done."))
    }

    @Test fun aLiveReplyWithAnIdKeepsEveryRowThatHasAnotherId() {
        val out = HistoryMerge.merge(doneRowsWithIds(), listOf(reply("Done.", "a9" to "Done.")))
        assertEquals(listOf("U:lights on", "A:Done.", "U:lights off", "A:Done.", "A:Done."), shown(out))
        assertEquals(listOf("u1", "a1", "u2", "a2"), out.filter { it.historic }.map { it.id })
    }

    @Test fun anAcknowledgedSendIsNeverTheRowOfAnotherId() {
        // The snapshot predates the send (no row m3): the older identical question is another message, and so is its answer.
        val rows = listOf(u("q", "m0"), a("a0", "m1"))
        val out = HistoryMerge.merge(rows, listOf(sent("q", ack = "m3"), reply("a3", "m4" to "a3")))
        assertEquals(listOf("U:q", "A:a0", "U:q", "A:a3"), shown(out))
        assertEquals(listOf("m0", "m1"), out.filter { it.historic }.map { it.id })
    }

    @Test fun everyMessageTheFinalLineShowsIsMatchedById() {
        // m1 streamed onto the line, the result joined m1 and m2, and m2's own event was bound to the line after it.
        val rows = listOf(u("old", "u0"), a("old a", "a0"), u("q", "u1"), a("A1", "m1"), a("B", "m2"))
        assertEquals(listOf("U:old", "A:old a", "U:q", "A:A1\n\nB"), merged(rows, sent("q"), reply("A1\n\nB", "m1" to "A1", "m2" to "B")))
    }

    @Test fun aTurnShownAsOneLineCoversTheNewestRunOfRows() {
        val rows = listOf(u("q1"), a("A1"), a("A2"), u("x"), a("A1"), a("A2"))
        assertEquals(listOf("U:q1", "A:A1", "A:A2", "U:x", "U:q2", "A:A1\n\nA2"), merged(rows, sent("q2"), reply("A1\n\nA2")))
    }

    @Test fun anOlderHistoryAnswersRowsAreNeverNewerLines() {
        // Request A and request B, answered in order: A's rows were made after B asked, but they are history, not live lines.
        val pairs = (1..10).flatMap { listOf("question $it", "answer $it") }
        val lines = mutableListOf<ChatLine>()
        val askedB = seq
        lines.addAll(pairs.mapIndexed { i, t -> row(i % 2 == 0, t) })   // A's answer applied
        val second = pairs.mapIndexed { i, t -> row(i % 2 == 0, t) }    // B's answer
        val out = HistoryMerge.merge(second, HistoryMerge.newerThan(lines, askedB))
        assertEquals(20, out.size)
        assertEquals(shown(second), shown(out))
    }

    @Test fun aLiveLineMadeAfterTheRequestSurvivesTheSnapshot() {
        val asked = seq
        val live = reply("typed elsewhere answer", "r9" to "typed elsewhere answer")
        val out = HistoryMerge.merge(listOf(u("q"), a("old")), HistoryMerge.newerThan(listOf(live), asked))
        assertEquals(listOf("U:q", "A:old", "A:typed elsewhere answer"), shown(out))
    }

    @Test fun aLiveMessageIsMatchedToAHistoryLineByIdOrByExactTextOnly() {
        val stored = a("Sure, here it is")
        val withId = a("stored", "m2")
        val rows = listOf(u("q"), stored, withId)
        assertNull("a prefix is not a match", HistoryMerge.matchReply(rows, emptySet(), "r-new", "Sure"))
        assertSame(stored, HistoryMerge.matchReply(rows, emptySet(), "r-new", "Sure, here it is"))
        assertSame("by id, whatever the wording", withId, HistoryMerge.matchReply(rows, emptySet(), "m2", "other wording"))
        assertNull("a row taken by an earlier message", HistoryMerge.matchReply(rows, setOf(stored), "r-new", "Sure, here it is"))
        assertSame(rows[0], HistoryMerge.matchUser(rows, emptySet(), "q"))
    }

    @Test fun aPhotoWithoutTextIsShownInTheScreensLanguage() {
        val english = "Please look at this photo."
        fun line(mine: Boolean, text: String, raw: String) = ChatLine(mine, text).also { it.raw = raw }
        // Sent from here (the wrapper is already in the screen's language), and a row from the history.
        assertEquals("TWIN (photo)", line(true, "$english (photo)", english).shownText(english, "TWIN"))
        assertEquals("TWIN", line(true, english, english).shownText(english, "TWIN"))
        // A caption that only contains the sentence, and Muse saying it, stay as they are.
        assertEquals("$english Now.", line(true, "$english Now.", "$english Now.").shownText(english, "TWIN"))
        assertEquals(english, line(false, english, "").shownText(english, "TWIN"))
    }
}
