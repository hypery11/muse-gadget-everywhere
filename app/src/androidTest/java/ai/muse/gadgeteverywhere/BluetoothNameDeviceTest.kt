package ai.muse.gadgeteverywhere

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Timer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    /** Takes a name [lag] ms after it was asked to, one after the other, as a real adapter does. */
    private class FakeRadio(start: String, private val lag: Long) : BluetoothName.Radio {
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
            if (lag == 0L) onAir += to else timer.schedule(lag) { onAir += to }
            return true
        }
        /** Every name it was asked for has landed. */
        val settled get() = onAir.size == asked.size + 1
    }

    private fun pretend(name: String, lag: Long = 0) = FakeRadio(name, lag).also { pretending = true; BluetoothName.radio = { it } }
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
        var touched = false
        pretending = true
        BluetoothName.radio = { touched = true; null }
        instrumentation.runOnMainSync {
            BluetoothName.giveBack()
            assertTrue("no thread is needed", noGiveBackRuns())
        }
        giveBacksAreOver()
        assertFalse(touched)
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
        BluetoothName.radio = {
            object : BluetoothName.Radio {
                override val on get() = adapter.isEnabled
                override val name: String? get() = adapter.name
                override fun rename(to: String) = false
            }
        }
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
        var cancelled = false
        var asked = false
        BluetoothName.radio = {
            object : BluetoothName.Radio {
                override val on get() = adapter.isEnabled
                override val name: String? get() = if (cancelled) adapter.name else own
                override fun rename(to: String) = adapter.setName(to).also { asked = true }
            }
        }
        val window = transport()
        var failure: Exception? = null
        val opening = thread { try { window.open(context, LENT) } catch (e: Exception) { failure = e } }
        eventually("the new name was asked for") { asked }
        instrumentation.runOnMainSync { window.shutdown() }
        assertTrue("cancelling waited for the name", opening.isAlive)
        cancelled = true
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
