package ai.muse.gadgeteverywhere

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootReceiverTest {
    private val boot = "android.intent.action.BOOT_COMPLETED"
    private val update = "android.intent.action.MY_PACKAGE_REPLACED"

    @Test fun startsAfterBootOrUpdateOnlyWhenPaired() {
        assertTrue(BootReceiver.shouldStart(boot, true))
        assertTrue(BootReceiver.shouldStart(update, true))
        assertFalse(BootReceiver.shouldStart(boot, false))
        assertFalse(BootReceiver.shouldStart(update, false))
        assertFalse(BootReceiver.shouldStart("android.intent.action.USER_PRESENT", true))
        assertFalse(BootReceiver.shouldStart(null, true))
    }
}
