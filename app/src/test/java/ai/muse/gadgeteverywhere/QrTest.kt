package ai.muse.gadgeteverywhere

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QrTest {
    @Test fun matrixHasAQuietZoneAndFitsLongLinks() {
        val link = "https://github.com/hypery11/muse-gadget-everywhere/issues/new?app_report=".padEnd(DeviceReport.LIMIT, 'a')
        val matrix = Qr.matrix(link)
        assertTrue("square", matrix.width == matrix.height)
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            if (x < 4 || y < 4 || x >= matrix.width - 4 || y >= matrix.height - 4) assertFalse("black at $x,$y", matrix[x, y])
        }
        // The finder pattern starts right after the quiet zone, so the zone is four modules and no more.
        assertTrue(matrix[4, 4])
    }
}
