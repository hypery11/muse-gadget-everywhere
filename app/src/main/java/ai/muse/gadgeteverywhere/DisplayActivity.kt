package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.media3.ui.PlayerView
import org.json.JSONObject

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class DisplayActivity : Activity(), MuseScreen {
    companion object {
        /** A card of the app's own ([SelfTest]): it shows without the service, and Muse is not told of it. */
        const val EXTRA_LOCAL = "local"
    }

    private var panel: CardPanel? = null
    private var playerView: PlayerView? = null
    private var job = ""

    override fun closeMuseScreen() = finish()

    override fun onCreate(state: Bundle?) { super.onCreate(state); render(intent) }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); render(intent) }

    private fun render(intent: Intent) {
        val local = intent.getBooleanExtra(EXTRA_LOCAL, false)
        val bridge = if (local) null else DeviceBridge.current ?: return finish()
        val request = try { JSONObject(intent.getStringExtra("request") ?: "{}") } catch (_: Exception) { return finish() }
        // What this window showed before is replaced, not hidden: nobody else has taken over.
        bridge?.museScreen?.clear()
        panel?.release()
        panel = null
        playerView?.player = null
        playerView = null
        job = request.optString("job_id")
        bridge?.museScreen = java.lang.ref.WeakReference(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (bridge != null && request.optString("mode") == "media") {
            playerView = PlayerView(this).apply { player = bridge.media.player; useController = true }
            setContentView(playerView)
            bridge.screen = JSONObject().put("state", "rendered").put("mode", "media").put("job_id", job)
            return
        }
        window.setBackgroundDrawableResource(R.color.bg)
        val card = CardPanel(this, request, this, local) { finish() }
        panel = card
        setContentView(card.root)
        card.open()
    }

    override fun onDestroy() {
        panel?.release()
        playerView?.player = null
        DeviceBridge.current?.let {
            if (it.museScreen.get() === this) {
                it.museScreen.clear()
                it.screen = JSONObject().put("state", "hidden").put("job_id", job)
            }
        }
        super.onDestroy()
    }
}
