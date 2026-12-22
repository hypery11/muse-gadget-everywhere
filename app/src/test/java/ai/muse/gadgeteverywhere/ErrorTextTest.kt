package ai.muse.gadgeteverywhere

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.w3c.dom.Element

class ErrorTextTest {
    /** The English strings as the file has them: name to (text, translatable). Unit tests run in the module's folder. */
    private val english: Map<String, Pair<String, Boolean>> by lazy {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/values/strings.xml")).getElementsByTagName("string")
        (0 until nodes.length).map { nodes.item(it) as Element }.associate {
            it.getAttribute("name") to (it.textContent.replace("\\'", "'") to (it.getAttribute("translatable") != "false"))
        }
    }
    private val names = R.string::class.java.fields.associate { it.getInt(null) to it.name }
    private fun englishOf(id: Int) = english.getValue(names.getValue(id))

    @Test fun everyKnownTextHasAResource() {
        for (raw in ErrorText.known.keys) {
            val (res, code) = ErrorText.resourceFor(raw) ?: throw AssertionError("no resource: $raw")
            assertNull(raw, code)
            // English screens show the sentence exactly as before, and the sentence can be translated.
            assertEquals(raw to true, englishOf(res))
        }
    }

    @Test fun refusedTextsKeepTheirCode() {
        for ((raw, code) in listOf(
            "Muse refused the call (HTTP 403). Calls may not be turned on for your account yet." to 403,
            "The Muse refused the upload (HTTP 500)" to 500,
            "The Muse refused the upload (HTTP 0)" to 0,
            "BLE advertising failed (-1) or cancelled" to -1,
            "at most 50 alarms and timers" to 50,
            "seconds must be 1..604800" to 604800,
        )) {
            val found = ErrorText.resourceFor(raw) ?: throw AssertionError("no resource: $raw")
            assertEquals(raw, code, found.second)
            assertEquals(raw, englishOf(found.first).first.replace("%1\$d", code.toString()))
        }
    }

    @Test fun theAlarmsPageCanSayWhyInItsLanguage() {
        // As the Alarms and timers page gets them; Muse gets the same English sentences.
        val time = runCatching { AlarmTimes.parseTime("7:61") }.exceptionOrNull()!!.message!!
        for (raw in listOf(time, "label must be 100 characters or less", "at most ${Alarms.MAX} alarms and timers", "seconds must be 1..${Alarms.MAX_TIMER_S}")) {
            val (res, code) = ErrorText.resourceFor(raw) ?: throw AssertionError("no resource: $raw")
            assertEquals(raw, englishOf(res).first.replace("%1\$d", code.toString()))
        }
    }

    @Test fun unknownTextsAreGeneric() {
        for (raw in listOf("", ErrorText.GENERIC, "PyException: boom", "The call failed (CancelledError)",
            "Not connected to Muse (ConnectionResetError)", "Muse refused the call (HTTP 403).")) assertNull(raw, ErrorText.resourceFor(raw))
        assertEquals(ErrorText.GENERIC, english.getValue("error_generic").first)
    }

    @Test fun aPhotoWithoutTextReachesMuseInEnglish() {
        // Not translatable: this one is the message itself. Its twin is what the screen shows.
        assertEquals("Please look at this photo." to false, english.getValue("chat_photo_only"))
        assertEquals("Please look at this photo." to true, english.getValue("chat_photo_only_shown"))
    }
}
