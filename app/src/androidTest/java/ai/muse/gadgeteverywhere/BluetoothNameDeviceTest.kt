package ai.muse.gadgeteverywhere

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Timer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.schedule
import kotlin.concurrent.thread

/**
 * The name the device has while setup is open, and its own name afterwards. The rules run on a pretend adapter, so they
 * are checked without Bluetooth too. The tests on the real one leave its name as they found it, and never print it.
 */
@SuppressLint("MissingPermission") // realAdapter() skips the test without the grants.
@RunWith(AndroidJUnit4::class)
class BluetoothNameDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val record = context.getSharedPreferences("bluetooth_name", Context.MODE_PRIVATE)
    private val realRadio = BluetoothName.radio
    private val windows = CopyOnWriteArrayList<Any>()
    private val transports = CopyOnWriteArrayList<BleTransport>()
    private var pretending = false
    private var leaving = false

    /** Takes what it [makes] of a name [lag] ms after it was asked to, one after the other, as a real adapter does. */
    private class FakeRadio(start: String, private val lag: Long, private val makes: (String) -> String) : BluetoothName.Radio {
        @Volatile var isOn = true
        @Volatile var refuses = false
        @Volatile var denied = false
        /** While this is set, the adapter doesn't answer a rename. */
        @Volatile var hold: CountDownLatch? = null
        val asked = CopyOnWriteArrayList<String>()
        /** Every name it has had, the first one included. */
        val onAir = CopyOnWriteArrayList(listOf(start))
        private val timer = Timer(true)

        override val on get() = isOn
        override val name: String? get() = if (denied) throw SecurityException("no permission") else onAir.last()
        override fun rename(to: String): Boolean {
            if (denied) throw SecurityException("no permission")
            asked += to
            hold?.await(10, TimeUnit.SECONDS)
            if (refuses || !isOn) return false
            if (lag == 0L) onAir += makes(to) else timer.schedule(lag) { onAir += makes(to) }
            return true
        }
        /** Every name it was asked for has landed. */
        val settled get() = onAir.size == asked.size + 1
    }

    private fun pretend(name: String, lag: Long = 0, makes: (String) -> String = { it }) =
        FakeRadio(name, lag, makes).also { pretending = true; BluetoothName.radio = { it } }
    private fun window() = Any().also { windows += it }

    private fun eventually(what: String, timeout: Long = 15000, test: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!test()) {
            assertTrue("not within $timeout ms: $what", SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(20)
        }
    }
    private fun noGiveBackRuns() = Thread.getAllStackTraces().keys.none { it.name == "bluetooth-name" }
    private fun giveBacksAreOver() = eventually("every give-back is over") { noGiveBackRuns() }
    private fun nothingIsRecorded() = record.all.isEmpty()

    @Before fun theDeviceHasItsOwnName() {
        // The record may be the only trace of the device's own name, so no test starts on top of one.
        eventually("a name lent earlier has gone back") { nothingIsRecorded() || BluetoothName.giveBackNow() }
    }

    @After fun everythingIsGivenBack() {
        if (leaving) return
        try {
            transports.forEach { it.shutdown() }
            windows.forEach { BluetoothName.giveBack(it) }
            BluetoothName.giveBack()
            giveBacksAreOver()
        } finally {
            if (pretending) record.edit().clear().commit()   // only ever the pretend adapter's name
            BluetoothName.radio = realRadio
        }
    }

    // -- The rules, on a pretend adapter ------------------------------------------

    @Test fun theOwnNameComesBack() {
        val radio = pretend("Living room")
        assertTrue(BluetoothName.lend(LENT))
        assertEquals(LENT, radio.name)
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("Living room", radio.name)
        assertTrue(nothingIsRecorded())
    }

    @Test fun aListedNameIsLeftAlone() {
        val radio = pretend("MuseGadget-112233")
        assertTrue(BluetoothName.lend(LENT))
        assertEquals(emptyList<String>(), radio.asked)
        assertTrue(nothingIsRecorded())
    }

    @Test fun lendingAgainKeepsTheFirstName() {
        val radio = pretend("Living room")
        assertTrue(BluetoothName.lend(LENT))
        assertTrue(BluetoothName.lend(LENT))
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("Living room", radio.name)
    }

    @Test fun aNameTheUserChangedIsLeftAlone() {
        val radio = pretend("Living room")
        assertTrue(BluetoothName.lend(LENT))
        radio.rename("My tablet")
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("My tablet", radio.name)
        assertTrue(nothingIsRecorded())
    }

    /** The user renames the device between two windows whose name never went back: the new name is now its own. */
    @Test fun aNameTheUserChangedIsTheOneThatComesBack() {
        val radio = pretend("Living room")
        assertTrue(BluetoothName.lend(LENT))
        radio.rename("My tablet")
        assertTrue(BluetoothName.lend(LENT))
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("My tablet", radio.name)
    }

    @Test fun withBluetoothOffTheNameWaits() {
        val radio = pretend("Living room")
        assertTrue(BluetoothName.lend(LENT))
        radio.isOn = false
        assertFalse(BluetoothName.giveBackNow())
        assertEquals("Living room", record.getString("own", null))
        radio.isOn = true
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("Living room", radio.name)
        assertTrue(nothingIsRecorded())
    }

    @Test fun aRefusedNameIsSaidSo() {
        val radio = pretend("Living room").apply { refuses = true }
        val start = SystemClock.elapsedRealtime()
        assertFalse(BluetoothName.lend(LENT))
        assertTrue(SystemClock.elapsedRealtime() - start < 6000)
        assertEquals("Living room", radio.name)
        assertTrue(nothingIsRecorded())
    }

    @Test fun withoutPermissionOrAdapterTheNameWaits() {
        val radio = pretend("Living room")
        assertTrue(BluetoothName.lend(LENT))
        radio.denied = true
        assertFalse(BluetoothName.giveBackNow())
        assertFalse(BluetoothName.lend(LENT))
        assertFalse(BluetoothName.giveBackNow())
        BluetoothName.radio = { null }
        assertFalse(BluetoothName.lend(LENT))
        assertFalse(BluetoothName.giveBackNow())
        assertEquals("Living room", record.getString("own", null))
        radio.denied = false
        BluetoothName.radio = { radio }
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("Living room", radio.name)
    }

    /** The app's start asks for the name back every time, and is on the main thread. */
    @Test fun withNothingLentNothingIsTouched() {
        val touched = AtomicBoolean()
        pretending = true
        BluetoothName.radio = { touched.set(true); null }
        instrumentation.runOnMainSync {
            BluetoothName.giveBack()
            assertTrue("no thread is needed", noGiveBackRuns())
        }
        giveBacksAreOver()
        assertFalse(touched.get())
    }

    /** Cancel comes while the new name is on its way: it still lands, and the own name has to follow it. */
    @Test fun aNameOnItsWayGoesBackAfterACancel() {
        val radio = pretend("Living room", lag = 1000)
        val window = window()
        val opening = thread { BluetoothName.lend(LENT, window) }
        eventually("the name was asked for") { radio.asked.isNotEmpty() }
        BluetoothName.giveBack(window)
        opening.join()
        giveBacksAreOver()
        eventually("all names have landed") { radio.settled }
        assertEquals(listOf("Living room", LENT, "Living room"), radio.onAir.toList())
        assertTrue(nothingIsRecorded())
    }

    /** An adapter that needs longer than a window waits for it. */
    @Test fun aNameThatLandsTooLateStillGoesBack() {
        val radio = pretend("Living room", lag = 5500)
        assertFalse(BluetoothName.lend(LENT))
        assertTrue(BluetoothName.giveBackNow())
        eventually("all names have landed") { radio.settled }
        assertEquals("Living room", radio.name)
    }

    /** The Muse app would list it, but it doesn't fit in the advertisement, so nobody would see it. */
    @Test fun aListedNameThatDoesNotFitIsNotGoodEnough() {
        val own = "MuseGadget in the living room"
        val radio = pretend(own)
        assertTrue(BluetoothName.lend(LENT))
        assertEquals(LENT, radio.name)
        assertTrue(BluetoothName.giveBackNow())
        assertEquals(own, radio.name)
        radio.refuses = true
        assertFalse("the name on air is still too long", BluetoothName.lend(LENT))
        assertTrue(nothingIsRecorded())
    }

    /** Some adapters shorten a name. It isn't the one that was asked for, but not one the user chose either. */
    @Test fun aNameTheAdapterShortenedStillGoesBack() {
        val radio = pretend("Living room") { it.take(14) }
        assertTrue(BluetoothName.lend(LENT))
        assertEquals("MuseGadget1A2B", radio.name)
        assertTrue(BluetoothName.lend(LENT))
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("Living room", radio.name)
        assertTrue(nothingIsRecorded())
    }

    @Test fun aNameShortenedUntilItIsNotListedStillGoesBack() {
        val radio = pretend("My room") { it.take(8) }
        assertFalse(BluetoothName.lend(LENT))
        assertEquals("MuseGadg", radio.name)
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("My room", radio.name)
        assertTrue(nothingIsRecorded())
    }

    /** The app is killed before it has seen what the adapter made of the name; only the name it asked for is recorded. */
    @Test fun aShortenedNameNobodySawStillGoesBack() {
        record.edit().putString("own", "Living room").putString("lent", LENT).commit()
        val radio = pretend("MuseGadget1A2B")
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("Living room", radio.name)
    }

    /** The same, and the adapter made capitals of what was asked for. */
    @Test fun aNameInCapitalsNobodySawStillGoesBack() {
        record.edit().putString("own", "Living room").putString("lent", LENT).commit()
        val radio = pretend(LENT.uppercase())
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("Living room", radio.name)
    }

    @Test fun aNameTheAdapterRewroteStillGoesBack() {
        val radio = pretend("LIVING ROOM") { it.uppercase() }
        assertTrue(BluetoothName.lend(LENT))
        assertEquals("MUSEGADGET1A2B3C", radio.name)
        assertTrue(BluetoothName.giveBackNow())
        assertEquals("LIVING ROOM", radio.name)
        assertTrue(nothingIsRecorded())
    }

    /** Also where the adapter changed the lent name, and also when the Muse app would list the user's new one. */
    @Test fun aNameTheUserChoseAfterAShortenedOneIsLeftAlone() {
        val radio = pretend("Living room") { it.take(14) }
        for (chosen in listOf("My tablet", "MuseGadget-Den")) {
            assertTrue(BluetoothName.lend(LENT))
            radio.rename(chosen)
            assertTrue(BluetoothName.giveBackNow())
            assertEquals(chosen, radio.name)
            assertTrue(nothingIsRecorded())
            radio.rename("Living room")
        }
    }

    /** The service can keep the app running for days after a give-back that failed. */
    @Test fun aScreenThatOpensTriesAgain() {
        val radio = pretend("Living room")
        val (first, second) = listOf(window(), window())
        assertTrue(BluetoothName.lend(LENT, first))
        radio.denied = true
        BluetoothName.giveBack(first)
        giveBacksAreOver()
        assertEquals("Living room", record.getString("own", null))
        radio.denied = false
        ActivityScenario.launch(LicensesActivity::class.java).use {
            eventually("the own name is back") { radio.name == "Living room" && nothingIsRecorded() }
        }
        assertTrue(BluetoothName.lend(LENT, second))
        ActivityScenario.launch(LicensesActivity::class.java).close()
        radio.staysLentUntil(second)
    }

    // -- A window's end never takes the name from a newer window -------------------

    private fun FakeRadio.staysLentUntil(last: Any) {
        val names = onAir.size
        giveBacksAreOver()
        assertEquals("the name on air changed under the open window", names, onAir.size)
        assertEquals(LENT, name)
        BluetoothName.giveBack(last)
        eventually("the own name is back") { name == "Living room" && nothingIsRecorded() }
    }

    @Test fun aGiveBackStillWaitingLeavesTheNextWindowItsName() {
        val radio = pretend("Living room")
        val (first, second) = listOf(window(), window())
        val answer = CountDownLatch(1)
        radio.hold = answer
        val opening = thread { BluetoothName.lend(LENT, first) }
        eventually("the first window waits for the adapter") { radio.asked.isNotEmpty() }
        instrumentation.runOnMainSync { BluetoothName.giveBack(first) }
        assertTrue("giving back waited for the adapter", opening.isAlive)
        var listed = false
        val next = thread { listed = BluetoothName.lend(LENT, second) }
        eventually("the second window waits for the first") { next.state == Thread.State.BLOCKED }
        answer.countDown()
        opening.join()
        next.join()
        assertTrue(listed)
        assertEquals("the name went back although a window had it", listOf("Living room"), radio.onAir.filter { it != LENT })
        radio.staysLentUntil(second)
    }

    @Test fun aGiveBackUnderWayEndsBeforeTheNextWindowGetsItsName() {
        val radio = pretend("Living room", lag = 400)
        val (first, second) = listOf(window(), window())
        assertTrue(BluetoothName.lend(LENT, first))
        BluetoothName.giveBack(first)
        eventually("the own name was asked for") { radio.asked.last() == "Living room" }
        assertTrue(BluetoothName.lend(LENT, second))
        assertTrue("the next window opened before all names had landed", radio.settled)
        radio.staysLentUntil(second)
    }

    @Test fun aNameWaitingForBluetoothLeavesTheNextWindowItsName() {
        val radio = pretend("Living room")
        val (first, second) = listOf(window(), window())
        assertTrue(BluetoothName.lend(LENT, first))
        radio.isOn = false
        BluetoothName.giveBack(first)
        giveBacksAreOver()
        assertEquals("Living room", record.getString("own", null))
        radio.isOn = true
        assertTrue(BluetoothName.lend(LENT, second))
        BluetoothName.giveBack()   // what Bluetooth turning on and the app's start do
        radio.staysLentUntil(second)
    }

    @Test fun aWindowGivesBackOnlyWhatItWasLent() {
        val radio = pretend("Living room")
        val (first, second) = listOf(window(), window())
        assertTrue(BluetoothName.lend(LENT, first))
        assertTrue(BluetoothName.lend(LENT, second))
        repeat(2) { BluetoothName.giveBack(first) }
        radio.staysLentUntil(second)
    }

    // -- The real adapter ----------------------------------------------------------

    private fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command)
        .let { ParcelFileDescriptor.AutoCloseInputStream(it).use { s -> s.readBytes() } }

    private fun realAdapter(): BluetoothAdapter {
        assumeTrue("BLE permissions not granted", Startup.missingBlePermissions(context).isEmpty())
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        assumeTrue("BLE advertising hardware unavailable", adapter?.isEnabled == true && adapter.bluetoothLeAdvertiser != null)
        return adapter!!
    }

    /** Runs [test] with the adapter and its own name, and sets that name again however the test ends. */
    private fun onTheRealAdapter(test: (BluetoothAdapter, String) -> Unit) {
        val adapter = realAdapter()
        val own = requireNotNull(adapter.name)
        try {
            test(adapter, own)
        } finally {
            if (!adapter.isEnabled) shell("svc bluetooth enable")
            eventually("Bluetooth is on", 30000) { adapter.isEnabled }
            transports.forEach { it.shutdown() }
            giveBacksAreOver()
            adapter.setName(own)
            eventually("the adapter has its name") { adapter.name == own }
        }
    }
    private fun transport() = BleTransport().also { transports += it }
    private fun refuseRenames(adapter: BluetoothAdapter) {
        BluetoothName.radio = {
            object : BluetoothName.Radio {
                override val on get() = adapter.isEnabled
                override val name: String? get() = adapter.name
                override fun rename(to: String) = false
            }
        }
    }

    @Test fun setupAdvertisesUnderTheLentName() = onTheRealAdapter { adapter, own ->
        val window = transport()
        window.open(context, LENT)
        assertTrue(window.listed)
        assertTrue(adapter.name == LENT)
        instrumentation.runOnMainSync { window.shutdown() }
        eventually("the own name is back", 5000) { adapter.name == own }
        eventually("the record is empty") { nothingIsRecorded() }
    }

    @Test fun aLongNameCanStillBeAdvertised() = onTheRealAdapter { adapter, _ ->
        refuseRenames(adapter)
        val long = "The tablet in the living room, 2nd floor"
        assertEquals(40, long.length)
        adapter.setName(long)
        eventually("the long name is there") { adapter.name == long }
        val window = transport()
        window.open(context, LENT)
        assertTrue(window.is_open())
        assertFalse(window.listed)
    }

    @Test fun anOldWindowsSecondShutdownLeavesTheNewOneItsName() = onTheRealAdapter { adapter, own ->
        val (old, new) = listOf(transport(), transport())
        old.open(context, LENT)
        new.open(context, LENT)   // shuts the old one down
        assertFalse(old.is_open())
        old.shutdown()
        giveBacksAreOver()
        assertTrue(new.is_open())
        assertTrue(adapter.name == LENT)
        new.shutdown()
        eventually("the own name is back") { adapter.name == own && nothingIsRecorded() }
    }

    /** The new name is real, but shows up only after the cancel: some adapters have it at once, others after seconds. */
    @Test fun cancellingSetupWhileItOpensGivesTheNameBack() = onTheRealAdapter { adapter, own ->
        val cancelled = AtomicBoolean()
        val asked = AtomicBoolean()
        BluetoothName.radio = {
            object : BluetoothName.Radio {
                override val on get() = adapter.isEnabled
                override val name: String? get() = if (cancelled.get()) adapter.name else own
                override fun rename(to: String) = adapter.setName(to).also { asked.set(true) }
            }
        }
        val window = transport()
        var failure: Exception? = null
        val opening = thread { try { window.open(context, LENT) } catch (e: Exception) { failure = e } }
        eventually("the new name was asked for") { asked.get() }
        instrumentation.runOnMainSync { window.shutdown() }
        assertTrue("cancelling waited for the name", opening.isAlive)
        cancelled.set(true)
        opening.join()
        assertTrue("$failure", failure is IllegalStateException)
        giveBacksAreOver()
        assertTrue(adapter.name == own)
        assertTrue(nothingIsRecorded())
    }

    @Test fun theNameComesBackWhenBluetoothIsTurnedOn() = onTheRealAdapter { adapter, own ->
        val window = transport()
        window.open(context, LENT)
        shell("svc bluetooth disable")
        eventually("Bluetooth is off", 30000) { adapter.state == BluetoothAdapter.STATE_OFF }
        window.shutdown()
        giveBacksAreOver()
        assertTrue(record.getString("own", null) == own)
        shell("svc bluetooth enable")
        eventually("the own name is back", 30000) { adapter.isEnabled && adapter.name == own && nothingIsRecorded() }
    }

    /** The pairing screen on a device that keeps its name, with a token that is made up: nothing pairs. */
    @Test fun thePairingScreenSaysWhenTheNameCouldNotChange() = onTheRealAdapter { adapter, own ->
        refuseRenames(adapter)
        Startup.ensurePython(context)
        val pairing = Python.getInstance().getModule("androidtv.pairing")
        val files = context.filesDir.absolutePath
        val token = File(context.filesDir, "musegadget/sdk_token")
        val saved = if (token.isFile) token.readBytes() else null
        try {
            pairing.callAttr("save_sdk_token", files, "mgst_" + "A".repeat(43))
            val wanted = pairing.callAttr("get_ble_name", files).toString()
            val text = context.getString(R.string.pair_setup_rename, wanted, own)
            assertTrue(wanted in text && own in text)
            ActivityScenario.launch(PairActivity::class.java).use { screen ->
                fun shows(label: String): TextView? {
                    var found: TextView? = null
                    screen.onActivity { found = find(it.window.decorView) { view -> view.text.toString() == label } }
                    return found
                }
                fun press(label: Int) = screen.onActivity { activity ->
                    requireNotNull(find(activity.window.decorView) { it.text.toString() == context.getString(label) }).performClick()
                }
                press(R.string.pair_open_setup)
                eventually("the screen says how to rename the device", 30000) { shows(text) != null }
                press(R.string.pair_cancel)
            }
            eventually("setup is closed") { Thread.getAllStackTraces().keys.none { it.name == "pairing" } }
            giveBacksAreOver()
            assertTrue(adapter.name == own)
            assertTrue(nothingIsRecorded())
        } finally {
            if (saved == null) token.delete() else token.writeBytes(saved)
        }
    }
    private fun find(view: View, match: (TextView) -> Boolean): TextView? {
        if (view is TextView && match(view)) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), match)?.let { return it }
        return null
    }

    /**
     * Half of a check done by hand, with -e leaveName true: it ends like an app that was killed while setup was open.
     * Afterwards force-stop the app and open it; the device then has its own name back.
     */
    @Test fun aNameLeftBehindComesBackWhenTheAppStarts() {
        assumeTrue("leaves the device with a lent name", InstrumentationRegistry.getArguments().getString("leaveName") == "true")
        val adapter = realAdapter()
        leaving = true
        assertTrue(BluetoothName.lend(LENT))
        assertTrue(adapter.name == LENT)
    }

    private companion object { const val LENT = "MuseGadget1A2B3C" }
}
