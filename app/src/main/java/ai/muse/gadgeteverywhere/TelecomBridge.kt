package ai.muse.gadgeteverywhere

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.Connection
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log

/**
 * Presents a Muse incoming call to Android Telecom as a self-managed call, so a Bluetooth
 * headset (e.g. glasses) can answer/reject it with its normal call gestures, exactly like a
 * cellular call. The in-app ringing UI stays the primary surface; this only mirrors the
 * ringing state into Telecom and routes headset answer/reject back into [IncomingCall].
 * Only mirrored while a headset is connected, so answering on a locked phone stays limited
 * to someone who has the headset. Everything is best-effort: if Telecom refuses (account
 * not enabled, OEM policy), ringing continues in-app only.
 */
object TelecomBridge {
    private const val TAG = "TelecomBridge"
    private const val ACCOUNT_ID = "muse_gadget"

    @Volatile private var active: Connection? = null

    internal fun handle(context: Context) = PhoneAccountHandle(
        ComponentName(context, GadgetConnectionService::class.java), ACCOUNT_ID)

    /** Registers (idempotently) the self-managed phone account and mirrors one ringing call. */
    fun incoming(context: Context, reason: String) {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val telecom = app.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return
            val handle = handle(app)
            val account = PhoneAccount.builder(handle, "Muse")
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .build()
            telecom.registerPhoneAccount(account)
            val extras = Bundle().apply {
                putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS,
                    Uri.fromParts(PhoneAccount.SCHEME_SIP, "muse", null))
                putString("reason", reason)
            }
            telecom.addNewIncomingCall(handle, extras)
        } catch (e: Exception) {
            Log.w(TAG, "addNewIncomingCall failed, in-app ringing only", e)
        }
    }

    /**
     * Ringing ended in-app. Answered: keep the connection active for the call's duration so
     * the headset hang-up gesture (HFP AT+CHUP) reaches onDisconnect. The SCO route is held
     * by CallAudio/ScoRoute, not Telecom; the connection is only a signalling mirror.
     */
    fun clear(answered: Boolean) {
        val c = active ?: return
        try {
            if (answered) {
                c.setActive()
            } else {
                active = null
                c.setDisconnected(DisconnectCause(DisconnectCause.MISSED))
                c.destroy()
            }
        } catch (e: Exception) {
            Log.w(TAG, "clear failed", e)
        }
    }

    /** The in-app call ended (either side): tear the Telecom mirror down. */
    fun callEnded() {
        val c = active
        active = null
        if (c == null) return
        try {
            c.setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
            c.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "callEnded failed", e)
        }
    }

    internal fun attach(c: Connection) { active = c }
    internal fun detach(c: Connection) { if (active === c) active = null }
}
