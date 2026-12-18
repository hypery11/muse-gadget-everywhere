package ai.muse.gadgeteverywhere

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What receiving a video call costs this device: upstream's receive path is Python, and the filter of its audio too. No network
 * and no Muse. It prints CPU time (tag VideoCost) and claims nothing about it; it fails only when the media that was built did
 * not all come through, because then the numbers mean nothing. Run it alone, with nothing else going on.
 */
@RunWith(AndroidJUnit4::class)
class VideoCostTest {
    @Test(timeout = 600_000) fun receivePathCost() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        Startup.ensurePython(instrumentation.targetContext)
        val builtins = Python.getInstance().builtins
        val scope = builtins.callAttr("dict")
        builtins.callAttr("exec", instrumentation.context.assets.open("video_cost.py").bufferedReader().use { it.readText() }, scope)
        val cost = JSONObject(scope.callAttr("get", "measure").call(MEDIA_S, ROUNDS).toString())
        Log.i(TAG, "${Build.SUPPORTED_ABIS[0]}, API ${Build.VERSION.SDK_INT}, Python ${cost.getString("python")}: $MEDIA_S s of media, " +
            "${cost.getInt("audio_packets")} audio packets, ${cost.getInt("video_packets")} video packets with ${cost.getInt("units")} units " +
            "at ${cost.getInt("video_kbit_per_s")} kbit/s, built in ${cost.getDouble("build_s")} s")
        val rounds = cost.getJSONArray("rounds")
        for (i in 0 until rounds.length()) {
            val round = rounds.getJSONObject(i)
            Log.i(TAG, "round ${i + 1}: audio ${round.getDouble("audio")}, video ${round.getDouble("video")}, both together ${round.getDouble("both")}, " +
                "sending ${round.getDouble("send")} ms of CPU per second of media (CPU share ${round.getDouble("cpu_share")})")
        }
    }

    private companion object {
        const val TAG = "VideoCost"
        const val MEDIA_S = 10
        const val ROUNDS = 3
    }
}
