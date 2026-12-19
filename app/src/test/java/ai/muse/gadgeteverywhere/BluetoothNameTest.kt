package ai.muse.gadgeteverywhere

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothNameTest {
    @Test fun theMuseAppListsTheseNames() {
        for (name in listOf("MuseGadget1A2B3C", "musegadget1a2b3c", "MuseGadget-112233", "Muse Gadget 112233", "MuseGadget-Disp-112233", "MG-W175-112233"))
            assertTrue(name, BluetoothName.listed(name))
        for (name in listOf(null, "", "iPlay_40", "Muse-112233", "Gadget-112233", "MuseGadget", "MuseGadget-", "MG-", "Chromecast"))
            assertFalse("$name", BluetoothName.listed(name))
    }

    @Test fun aNameFitsInTwentyFourBytes() {
        assertTrue(BluetoothName.fits("a".repeat(24)))
        assertFalse(BluetoothName.fits("a".repeat(25)))
        assertTrue(BluetoothName.fits("客廳的平板電腦嗎"))     // 24 bytes
        assertFalse(BluetoothName.fits("客廳的平板電腦在這"))   // 27 bytes
    }
}
