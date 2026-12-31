package ai.muse.gadgeteverywhere

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log

/**
 * Self-managed ConnectionService: Telecom creates a Connection here when [TelecomBridge]
 * mirrors a ringing Muse call. Headset answer/reject gestures arrive as onAnswer/onReject.
 */
class GadgetConnectionService : ConnectionService() {
    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection {
        val connection = object : Connection() {
            override fun onAnswer() {
                Log.i(TAG, "headset answer")
                setActive()
                Handler(Looper.getMainLooper()).post { IncomingCall.answer() }
            }

            override fun onReject() {
                Log.i(TAG, "headset reject")
                setDisconnected(DisconnectCause(DisconnectCause.REJECTED))
                destroy()
                TelecomBridge.detach(this)
                Handler(Looper.getMainLooper()).post { IncomingCall.decline() }
            }

            override fun onDisconnect() {
                // Headset hang-up gesture during the call: end the in-app call too.
                setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
                destroy()
                TelecomBridge.detach(this)
                Handler(Looper.getMainLooper()).post { CallSession.hangUp("hung_up") }
            }
        }
        if (Build.VERSION.SDK_INT >= 26) connection.connectionProperties = Connection.PROPERTY_SELF_MANAGED
        connection.setAudioModeIsVoip(true)
        request.address?.let { connection.setAddress(it, TelecomManager.PRESENTATION_ALLOWED) }
        connection.setCallerDisplayName("Muse", TelecomManager.PRESENTATION_ALLOWED)
        // Telecom creates this a moment after the call starts ringing. If it already ended
        // (declined or missed in-app), nothing would ever end a ringing mirror: close it
        // instead. If it was answered in-app meanwhile, mirror the live call so the headset
        // hang-up gesture still works.
        when {
            IncomingCall.ringing != null -> {
                connection.setRinging()
                TelecomBridge.attach(connection)
            }
            CallSession.isActive() -> {
                connection.setActive()
                TelecomBridge.attach(connection)
            }
            else -> {
                connection.setDisconnected(DisconnectCause(DisconnectCause.MISSED))
                connection.destroy()
            }
        }
        return connection
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ) {
        Log.w(TAG, "Telecom refused incoming connection; in-app ringing only")
    }

    private companion object { const val TAG = "GadgetConnSvc" }
}
