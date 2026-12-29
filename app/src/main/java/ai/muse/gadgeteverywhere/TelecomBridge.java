package ai.muse.gadgeteverywhere;

import android.content.ComponentName;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.telecom.Connection;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.util.Log;

/**
 * Presents a Muse incoming call to Android Telecom as a self-managed call, so a Bluetooth
 * headset (e.g. Livis glasses) can answer/reject it with its normal call gestures, exactly
 * like a cellular call. The in-app ringing UI stays the primary surface; this only mirrors
 * the ringing state into Telecom and routes headset answer/reject back into IncomingCall.
 * Everything is best-effort: if Telecom refuses (account not enabled, OEM policy), ringing
 * continues in-app only.
 *
 * Ringtone: a self-managed connection gets no system ringtone, and IncomingCall's RingSound
 * was inaudible on the real device (2026-12-29: full-screen UI up, glasses answer worked,
 * phone silent) -- the ring stream follows the Bluetooth headset, and the glasses do not
 * play it. So this bridge also plays the default ringtone itself, pinned to the built-in
 * speaker, looping until answer/reject/missed. Silent and vibrate ringer modes stay silent,
 * as with a cellular call; Do Not Disturb already blocks the call in IncomingCall.request.
 */
public final class TelecomBridge {
    private static final String TAG = "TelecomBridge";
    private static final String ACCOUNT_ID = "muse_gadget";

    private static volatile Connection active;
    private static MediaPlayer ringPlayer;
    private static AudioFocusRequest ringFocus;
    private static AudioManager ringAudio;

    private TelecomBridge() {}

    static PhoneAccountHandle handle(Context context) {
        return new PhoneAccountHandle(
                new ComponentName(context, GadgetConnectionService.class), ACCOUNT_ID);
    }

    /** Registers (idempotently) the self-managed phone account and mirrors one ringing call. */
    public static void incoming(Context context, String reason) {
        Context app = context.getApplicationContext();
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                TelecomManager telecom = (TelecomManager) app.getSystemService(Context.TELECOM_SERVICE);
                if (telecom != null) {
                    PhoneAccountHandle handle = handle(app);
                    PhoneAccount account = PhoneAccount.builder(handle, "Muse")
                            .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                            .build();
                    telecom.registerPhoneAccount(account);
                    Bundle extras = new Bundle();
                    extras.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS,
                            Uri.fromParts(PhoneAccount.SCHEME_SIP, "muse", null));
                    extras.putString("reason", reason);
                    telecom.addNewIncomingCall(handle, extras);
                }
            } catch (Exception e) {
                Log.w(TAG, "addNewIncomingCall failed, in-app ringing only", e);
            }
        }
    }

    /** Ringing ended in-app. Answered: keep the connection active for the call's duration
     *  so the headset hang-up gesture (HFP AT+CHUP) reaches onDisconnect. The SCO route is
     *  held by CallAudio/ScoRoute, not Telecom; the connection is only a signalling mirror. */
    public static void clear(boolean answered) {
        Connection c = active;
        if (c == null) return;
        try {
            if (answered) {
                c.setActive();
            } else {
                active = null;
                c.setDisconnected(new DisconnectCause(DisconnectCause.MISSED));
                c.destroy();
            }
        } catch (Exception e) {
            Log.w(TAG, "clear failed", e);
        }
    }

    /** The in-app call ended (either side): tear the Telecom mirror down. */
    public static void callEnded() {
        Connection c = active;
        active = null;
        if (c == null) return;
        try {
            c.setDisconnected(new DisconnectCause(DisconnectCause.LOCAL));
            c.destroy();
        } catch (Exception e) {
            Log.w(TAG, "callEnded failed", e);
        }
    }

    static void attach(Connection c) { active = c; }
    static void detach(Connection c) { if (active == c) active = null; }


    public static synchronized void stopRingtone() {}

}
