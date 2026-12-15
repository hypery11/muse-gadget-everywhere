package ai.muse.gadgeteverywhere;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** Target of the developer-mode service test. */
public class IntentProbeService extends Service {
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) IntentProbe.record(intent);
        stopSelf(startId);
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
