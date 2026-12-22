package ai.muse.gadgeteverywhere

import java.net.URLEncoder

/** What a device report says about the device itself. No identifiers. */
data class DeviceFacts(
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val sdk: Int,
    val appVersion: String,
    val variant: String,
    val abi: String,
    val pageSize: Long,
    val kind: String,
    val bluetooth: String,
    val advertising: Boolean?,
    val microphone: Boolean,
    val camera: Boolean,
    val touch: Boolean,
    val paired: Boolean?,
    val connected: Boolean,
)

enum class Step(val title: String) {
    ADVERTISING("Bluetooth advertising"),
    CAST("Cast receivers"),
    SPEAKER("Speaker"),
    MICROPHONE("Microphone"),
    CAMERA("Camera"),
    CARD("Card on screen"),
    ALARM("Alarm sound"),
}

enum class Outcome(val word: String) { OK("ok"), PROBLEM("problem"), ABSENT("not on this device"), SKIPPED("skipped") }

data class StepResult(val step: Step, val outcome: Outcome, val note: String = "")

data class HealthLine(val status: String, val name: String)

/**
 * The text of a device report, in English and ASCII. The prefilled issue link and the plain text each hold at most
 * [LIMIT] characters: the health check is dropped first, then the notes, and last the device names are cut short.
 * A health check that was not [finished] in time is one line that says so.
 */
object DeviceReport {
    const val LIMIT = 1500
    const val FORM = "https://github.com/hypery11/muse-gadget-everywhere/issues/new"
    private const val SHORT_NAME = 40

    fun title(f: DeviceFacts): String = "[Device] ${name(f)}, Android ${ascii(f.androidRelease)}"

    fun deviceField(f: DeviceFacts): String = "${name(f)}, Android ${ascii(f.androidRelease)} / API ${f.sdk}"

    fun buildField(f: DeviceFacts): String = ascii("${f.appVersion}, ${f.variant}, ${f.abi}, ${f.pageSize}")

    fun appReport(f: DeviceFacts, steps: List<StepResult>, health: List<HealthLine>, finished: Boolean = true): String = buildList {
        val advertising = f.advertising?.let(::yesNo) ?: "unknown"
        add("Kind: ${ascii(f.kind)}")
        add("Bluetooth: ${ascii(f.bluetooth)}, advertising $advertising")
        add("Microphone: ${yesNo(f.microphone)}; Camera: ${yesNo(f.camera)}; Touch screen: ${yesNo(f.touch)}")
        add("Paired: ${f.paired?.let(::yesNo) ?: "unknown"}; Connected to Muse: ${yesNo(f.connected)}")
        if (steps.isNotEmpty()) add("Self-test:")
        for (result in steps) {
            val note = if (result.note.isBlank()) "" else " (${ascii(result.note)})"
            add("- ${result.step.title}: ${result.outcome.word}$note")
        }
        if (!finished) add("Health check: did not finish")
        else if (health.isNotEmpty()) add("Health check:")
        for (line in health) add("- ${ascii(line.status).uppercase()} ${ascii(line.name)}")
    }.joinToString("\n")

    fun issueUrl(f: DeviceFacts, steps: List<StepResult>, health: List<HealthLine>, finished: Boolean = true): String =
        fit(f, steps, health) { facts, results, lines ->
            "$FORM?template=device_report.yml" +
                "&title=${encode(title(facts))}" +
                "&device=${encode(deviceField(facts))}" +
                "&build=${encode(buildField(facts))}" +
                "&app_report=${encode(appReport(facts, results, lines, finished))}"
        }

    fun plainText(f: DeviceFacts, steps: List<StepResult>, health: List<HealthLine>, finished: Boolean = true): String =
        fit(f, steps, health) { facts, results, lines ->
            "${title(facts)}\nDevice: ${deviceField(facts)}\nBuild: ${buildField(facts)}\n" +
                appReport(facts, results, lines, finished)
        }

    /** The first rendering that is short enough, each one leaving out more than the one before. */
    private fun fit(
        f: DeviceFacts,
        steps: List<StepResult>,
        health: List<HealthLine>,
        render: (DeviceFacts, List<StepResult>, List<HealthLine>) -> String,
    ): String {
        val full = render(f, steps, health)
        if (full.length <= LIMIT) return full
        val noHealth = render(f, steps, emptyList())
        if (noHealth.length <= LIMIT) return noHealth
        val bare = steps.map { it.copy(note = "") }
        val noNotes = render(f, bare, emptyList())
        if (noNotes.length <= LIMIT) return noNotes
        val short = f.copy(manufacturer = f.manufacturer.take(SHORT_NAME), model = f.model.take(SHORT_NAME))
        return render(short, bare, emptyList())
    }

    private fun name(f: DeviceFacts) = ascii("${f.manufacturer} ${f.model}")

    private fun yesNo(value: Boolean) = if (value) "yes" else "no"

    /** One line of printable ASCII: line breaks and tabs become spaces, anything else outside it a question mark. */
    private fun ascii(text: String): String = buildString {
        text.codePoints().forEach {
            append(
                when {
                    it in ' '.code..'~'.code -> it.toChar()
                    Character.isWhitespace(it) -> ' '
                    else -> '?'
                }
            )
        }
    }

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
}
