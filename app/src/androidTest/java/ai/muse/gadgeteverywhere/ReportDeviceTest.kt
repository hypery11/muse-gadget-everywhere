package ai.muse.gadgeteverywhere

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReportDeviceTest {
    @Test fun qrRoundTrips() {
        val link = filled("${DeviceReport.FORM}?template=device_report.yml&app_report=", "Kind%3A%20phone%0A")
        val text = filled("[Device] Google Pixel 8, Android 15\n", "- Speaker: ok (quiet at first)\n")
        val scanner = BarcodeScanning.getClient()
        try {
            for (payload in listOf(link, text)) {
                assertEquals(DeviceReport.LIMIT, payload.length)
                val bitmap = Qr.bitmap(payload, 900)
                assertTrue("${bitmap.width} px", bitmap.width <= 900 && bitmap.height == bitmap.width)
                val codes = Tasks.await(scanner.process(InputImage.fromBitmap(bitmap, 0)), 30, TimeUnit.SECONDS)
                assertEquals(listOf(payload), codes.map { it.rawValue })
            }
        } finally {
            scanner.close()
        }
    }

    /** [head] followed by [line] over and over, cut to the longest report there can be. */
    private fun filled(head: String, line: String) = (head + line.repeat(DeviceReport.LIMIT)).take(DeviceReport.LIMIT)
}
