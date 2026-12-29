package ai.muse.gadgeteverywhere;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccount;
import android.telecom.TelecomManager;
import android.util.Log;

/**
 * Self-managed ConnectionService: Telecom creates a Connection here when TelecomBridge
 * mirrors a ringing Muse call. Headset answer/reject gestures arrive as onAnswer/onReject.
 */
public final class GadgetConnectionService extends ConnectionService {
    private static final String TAG = "GadgetConnSvc";

    @Override
    public Connection onCreateIncomingConnection(
            android.telecom.PhoneAccountHandle connectionManagerPhoneAccount,
            ConnectionRequest request) {
        Connection connection = new Connection() {
            @Override
            public void onAnswer() {
                Log.i(TAG, "headset answer");
                setActive();
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        callIncoming("answer");
                    } catch (Exception e) {
                        Log.w(TAG, "answer failed", e);
                    }
                });
            }

            @Override
            public void onReject() {
                Log.i(TAG, "headset reject");
                setDisconnected(new DisconnectCause(DisconnectCause.REJECTED));
                destroy();
                TelecomBridge.detach(this);
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        callIncoming("decline");
                    } catch (Exception e) {
                        Log.w(TAG, "decline failed", e);
                    }
                });
            }

            @Override
            public void onDisconnect() {
                // Headset hang-up gesture during the call: end the in-app call too.
                setDisconnected(new DisconnectCause(DisconnectCause.LOCAL));
                destroy();
                TelecomBridge.detach(this);
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        Class<?> cls = Class.forName("ai.muse.gadgeteverywhere.CallSession");
                        Object instance = cls.getField("INSTANCE").get(null);
                        cls.getMethod("hangUp", String.class).invoke(instance, "hung_up");
                    } catch (Exception e) {
                        Log.w(TAG, "hangUp failed", e);
                    }
                });
            }
        };
        connection.setConnectionProperties(Connection.PROPERTY_SELF_MANAGED);
        connection.setAudioModeIsVoip(true);
        Uri address = request.getAddress();
        if (address != null) {
            connection.setAddress(address, TelecomManager.PRESENTATION_ALLOWED);
        }
        connection.setCallerDisplayName("Muse", TelecomManager.PRESENTATION_ALLOWED);
        connection.setRinging();
        TelecomBridge.attach(connection);
        return connection;
    }

    /** IncomingCall is Kotlin: answer() is internal (answer$<module> in bytecode), decline() is public. */
    private static void callIncoming(String what) throws Exception {
        Class<?> cls = Class.forName("ai.muse.gadgeteverywhere.IncomingCall");
        Object instance = cls.getField("INSTANCE").get(null);
        for (java.lang.reflect.Method m : cls.getMethods()) {
            if (m.getName().equals(what) || m.getName().startsWith(what + "$")) {
                m.invoke(instance);
                return;
            }
        }
        throw new NoSuchMethodException(what);
    }

    @Override
    public void onCreateIncomingConnectionFailed(
            android.telecom.PhoneAccountHandle connectionManagerPhoneAccount,
            ConnectionRequest request) {
        Log.w(TAG, "Telecom refused incoming connection; in-app ringing only");
    }
}
