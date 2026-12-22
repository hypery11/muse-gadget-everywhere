package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class DeviceReportTest {
    private val chromecast = DeviceFacts(
        manufacturer = "Google", model = "Chromecast", androidRelease = "12", sdk = 31,
        appVersion = "0.6.0-beta.1", variant = "universal", abi = "armeabi-v7a", pageSize = 4096, kind = "TV",
        bluetooth = "on", advertising = true, microphone = false, camera = false, touch = false,
        paired = true, connected = true,
    )

    private fun steps(noteLength: Int) = Step.values().map { StepResult(it, Outcome.OK, "n".repeat(noteLength)) }

    private fun health(lines: Int) = (1..lines).map { HealthLine("warn", "Battery optimisation $it") }

    private fun decoded(url: String) = URLDecoder.decode(url, "UTF-8")

    @Test fun titleAndFieldsUseTheFixedFormat() {
        assertEquals("[Device] Google Chromecast, Android 12", DeviceReport.title(chromecast))
        assertEquals("Google Chromecast, Android 12 / API 31", DeviceReport.deviceField(chromecast))
        assertEquals("0.6.0-beta.1, universal, armeabi-v7a, 4096", DeviceReport.buildField(chromecast))
    }

    @Test fun appReportHasTheFixedLines() {
        val report = DeviceReport.appReport(
            chromecast, listOf(StepResult(Step.CAST, Outcome.OK, "found 2")), listOf(HealthLine("warn", "Battery")),
        )
        assertEquals(
            "Kind: TV\nBluetooth: on, advertising yes\nMicrophone: no; Camera: no; Touch screen: no\n" +
                "Paired: yes; Connected to Muse: yes\nSelf-test:\n- Cast receivers: ok (found 2)\n" +
                "Health check:\n- WARN Battery",
            report,
        )
    }

    @Test fun appReportSaysUnknownAndLeavesOutEmptySections() {
        val report = DeviceReport.appReport(chromecast.copy(advertising = null, paired = null), emptyList(), emptyList())
        assertTrue(report.contains("advertising unknown"))
        assertTrue(report.contains("Paired: unknown"))
        assertFalse(report.contains("Self-test"))
        assertFalse(report.contains("Health check"))
    }

    @Test fun aHealthCheckThatDidNotFinishSaysSo() {
        val report = DeviceReport.appReport(chromecast, emptyList(), emptyList(), finished = false)
        assertTrue(report, report.endsWith("\nPaired: yes; Connected to Muse: yes\nHealth check: did not finish"))
        // The line stays when everything else has to be cut short.
        val long = chromecast.copy(manufacturer = "m".repeat(3000), model = "x".repeat(3000))
        for (text in listOf(DeviceReport.plainText(long, steps(300), emptyList(), finished = false),
            decoded(DeviceReport.issueUrl(long, steps(300), emptyList(), finished = false)))) {
            assertTrue(text, text.endsWith("Health check: did not finish"))
        }
        assertTrue(DeviceReport.issueUrl(long, steps(300), emptyList(), finished = false).length <= DeviceReport.LIMIT)
    }

    @Test fun appReportListsEveryStepWithItsWord() {
        val report = DeviceReport.appReport(
            chromecast,
            listOf(
                StepResult(Step.ADVERTISING, Outcome.OK), StepResult(Step.SPEAKER, Outcome.PROBLEM),
                StepResult(Step.CAMERA, Outcome.ABSENT), StepResult(Step.ALARM, Outcome.SKIPPED),
            ),
            emptyList(),
        )
        assertTrue(report.contains("- Bluetooth advertising: ok\n"))
        assertTrue(report.contains("- Speaker: problem\n"))
        assertTrue(report.contains("- Camera: not on this device\n"))
        assertTrue(report.endsWith("- Alarm sound: skipped"))
    }

    @Test fun issueUrlUsesTheFormAndFieldIds() {
        val url = DeviceReport.issueUrl(chromecast, steps(0), health(2))
        assertTrue(url.startsWith(DeviceReport.FORM + "?template=device_report.yml&title="))
        for (id in listOf("&device=", "&build=", "&app_report=")) assertTrue(id, url.contains(id))
        assertTrue(url.contains("%20"))
        assertFalse(url.contains("+"))
        assertFalse(url.contains("&kind="))
        assertFalse(url.contains("&overall="))
    }

    @Test fun issueUrlStaysWithinLimitAndDropsHealthFirst() {
        assertTrue(DeviceReport.issueUrl(chromecast, steps(5), health(2)).contains("Health%20check"))

        // Health goes first; the notes stay.
        val noHealth = DeviceReport.issueUrl(chromecast, steps(40), health(15))
        assertTrue(noHealth.length <= DeviceReport.LIMIT)
        assertFalse(noHealth.contains("Health%20check"))
        assertTrue(decoded(noHealth).contains("(" + "n".repeat(40) + ")"))

        val long = chromecast.copy(model = "M".repeat(200))
        val url = DeviceReport.issueUrl(long, steps(60), health(15))
        assertTrue(url.length <= DeviceReport.LIMIT)
        assertFalse(url.contains("Health%20check"))
        assertTrue(url.contains("Self-test"))

        // Then the notes go, and the model is still whole.
        val noNotes = DeviceReport.issueUrl(long, steps(200), health(15))
        assertTrue(noNotes.length <= DeviceReport.LIMIT)
        assertFalse(noNotes.contains("nnn"))
        assertTrue(noNotes.contains("M".repeat(200)))

        // The model is cut last.
        val cut = DeviceReport.issueUrl(chromecast.copy(model = "M".repeat(900)), steps(60), health(15))
        assertTrue(cut.length <= DeviceReport.LIMIT)
        assertTrue(cut.contains("M".repeat(40)))
        assertFalse(cut.contains("M".repeat(41)))
        assertTrue(cut.contains("Self-test"))
    }

    @Test fun everythingIsAscii() {
        val facts = chromecast.copy(model = "小米 電視 ✓")
        val steps = listOf(StepResult(Step.CAST, Outcome.OK, "客廳\n📺"))
        val health = listOf(HealthLine("warn", "電池"))
        assertEquals("Google ?? ?? ?, Android 12 / API 31", DeviceReport.deviceField(facts))
        val texts = listOf(
            DeviceReport.title(facts), DeviceReport.deviceField(facts), DeviceReport.buildField(facts),
            DeviceReport.appReport(facts, steps, health), DeviceReport.plainText(facts, steps, health),
            decoded(DeviceReport.issueUrl(facts, steps, health)),
        )
        for (text in texts) assertTrue(text, text.all { it == '\n' || it in ' '..'~' })
        assertTrue(DeviceReport.appReport(facts, steps, health).contains("- Cast receivers: ok (?? ?)"))
    }

    @Test fun plainTextStaysWithinLimit() {
        val full = DeviceReport.plainText(chromecast, steps(5), health(2))
        assertTrue(full.startsWith("[Device] Google Chromecast, Android 12\n"))
        assertTrue(full.contains("Device: Google Chromecast, Android 12 / API 31\n"))
        assertTrue(full.contains("Build: 0.6.0-beta.1, universal, armeabi-v7a, 4096\n"))
        assertTrue(full.contains("Health check:"))

        val noHealth = DeviceReport.plainText(chromecast, steps(60), health(30))
        assertTrue(noHealth.length <= DeviceReport.LIMIT)
        assertFalse(noHealth.contains("Health check"))
        assertTrue(noHealth.contains("(" + "n".repeat(60) + ")"))

        val long = chromecast.copy(model = "M".repeat(200))
        val noNotes = DeviceReport.plainText(long, steps(200), health(15))
        assertTrue(noNotes.length <= DeviceReport.LIMIT)
        assertFalse(noNotes.contains("nnn"))
        assertTrue(noNotes.contains("M".repeat(200)))

        val cut = DeviceReport.plainText(chromecast.copy(model = "M".repeat(900)), steps(60), health(15))
        assertTrue(cut.length <= DeviceReport.LIMIT)
        assertTrue(cut.contains("M".repeat(40)))
        assertFalse(cut.contains("M".repeat(41)))
        assertTrue(cut.contains("Self-test"))
    }
}
