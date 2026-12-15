package ai.muse.gadgeteverywhere;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Target of the developer-mode broadcast test. */
public class IntentProbeReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) { IntentProbe.record(intent); }
}
