package ai.muse.gadgeteverywhere

import ai.muse.gadgeteverywhere.ReportInvite.State.DONE
import ai.muse.gadgeteverywhere.ReportInvite.State.SHOWING
import ai.muse.gadgeteverywhere.ReportInvite.State.WAITING
import org.junit.Assert.assertEquals
import org.junit.Test

class ReportInviteTest {
    @Test fun walksOnceAndStaysDone() {
        assertEquals(SHOWING, ReportInvite.next(WAITING, "connected"))
        assertEquals(WAITING, ReportInvite.next(WAITING, "dismissed"))
        assertEquals(WAITING, ReportInvite.next(WAITING, "reported"))
        assertEquals(SHOWING, ReportInvite.next(SHOWING, "connected"))
        assertEquals(DONE, ReportInvite.next(SHOWING, "dismissed"))
        assertEquals(DONE, ReportInvite.next(SHOWING, "reported"))
        for (event in listOf("connected", "dismissed", "reported")) assertEquals(DONE, ReportInvite.next(DONE, event))
    }
}
