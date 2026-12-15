package ai.muse.gadgeteverywhere;

import android.content.Intent;
import android.os.Bundle;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * What the probe receiver and service saw. They run in the test package's own process, which is
 * not the one the tests run in, so the test reads this through {@link IntentProbeProvider}.
 * Plain Java: that process has no Kotlin runtime.
 */
final class IntentProbe {
    private static volatile CountDownLatch latch = new CountDownLatch(1);
    private static volatile Bundle seen;

    private IntentProbe() { }

    static synchronized void reset() { seen = null; latch = new CountDownLatch(1); }

    static void record(Intent intent) {
        Bundle result = new Bundle();
        result.putString("action", intent.getAction());
        Bundle extras = new Bundle();
        if (intent.getExtras() != null) {
            for (String key : intent.getExtras().keySet()) extras.putString(key, intent.getStringExtra(key));
        }
        result.putBundle("extras", extras);
        seen = result;
        latch.countDown();
    }

    /** The recorded intent, or null if none arrived within the time. */
    static Bundle await(long millis) throws InterruptedException {
        return latch.await(millis, TimeUnit.MILLISECONDS) ? seen : null;
    }
}
