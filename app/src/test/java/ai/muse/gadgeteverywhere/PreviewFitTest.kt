package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewFitTest {
    /** Width and height of the picture on the screen, after the scaling and the turn. */
    private fun shown(viewWidth: Int, viewHeight: Int, fit: PreviewFit): Pair<Float, Float> {
        val width = viewWidth * fit.scaleX; val height = viewHeight * fit.scaleY
        return if (fit.degrees % 180 == 0) width to height else height to width
    }
    private fun check(expected: Pair<Float, Float>, viewWidth: Int, viewHeight: Int, sensor: Int, display: Int, bufferWidth: Int = 1280, bufferHeight: Int = 960): PreviewFit {
        val fit = PreviewFit.of(viewWidth, viewHeight, bufferWidth, bufferHeight, sensor, display)
        val (width, height) = shown(viewWidth, viewHeight, fit)
        assertEquals("width", expected.first, width, 1f); assertEquals("height", expected.second, height, 1f)
        assertTrue("inside the view", width <= viewWidth + 1f && height <= viewHeight + 1f)
        return fit
    }

    @Test fun aPhoneHeldUprightShowsAnUprightPicture() { assertEquals(0, check(675f to 900f, 1080, 900, sensor = 90, display = 0).degrees) }

    @Test fun turnedOnItsSideThePictureIsWideAndTurnedBack() {
        assertEquals(-90, check(800f to 600f, 1800, 600, sensor = 90, display = 90).degrees)
        assertEquals(-270, check(800f to 600f, 1800, 600, sensor = 90, display = 270).degrees)
    }

    @Test fun aScreenThatIsWideByNatureNeedsNoTurn() { assertEquals(0, check(1066.7f to 600f, 1920, 600, sensor = 0, display = 0, bufferWidth = 1280, bufferHeight = 720).degrees) }

    @Test fun aWideTabletHeldUprightShowsAnUprightPicture() { check(450f to 600f, 1200, 600, sensor = 0, display = 90) }

    @Test fun aNarrowViewLimitsTheWidth() { check(400f to 300f, 400, 900, sensor = 0, display = 0) }

    @Test fun nothingIsChangedBeforeTheSizesAreKnown() {
        for (fit in listOf(PreviewFit.of(0, 0, 1280, 960, 90, 0), PreviewFit.of(1080, 900, 0, 0, 90, 0))) {
            assertEquals(1f, fit.scaleX, 0f); assertEquals(1f, fit.scaleY, 0f); assertEquals(0, fit.degrees)
        }
    }
}
