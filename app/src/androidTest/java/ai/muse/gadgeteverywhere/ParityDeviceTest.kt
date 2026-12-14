package ai.muse.gadgeteverywhere

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Parity features checked on a real Android runtime. */
@RunWith(AndroidJUnit4::class)
class ParityDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun eventually(timeout: Long = 10000, test: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (test()) return
            Thread.sleep(150)
        }
        assertTrue("condition was not observed within ${timeout}ms", test())
    }

    private fun texts(view: View, into: MutableList<String> = mutableListOf()): List<String> {
        if (view is TextView) into.add(view.text.toString())
        if (view is ViewGroup) for (i in 0 until view.childCount) texts(view.getChildAt(i), into)
        return into
    }

    @Test fun healthCheckRunsWithoutTheService() {
        instrumentation.runOnMainSync { GadgetService.stop(context) }
        instrumentation.runOnMainSync {
            context.startActivity(Intent(context, ProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        eventually { GadgetApplication.visibleActivity.get() is ProbeActivity }
        val activity = GadgetApplication.visibleActivity.get()!!
        eventually {
            var rows = emptyList<String>()
            instrumentation.runOnMainSync { rows = texts(activity.window.decorView) }
            rows.any { it == "Pairing" } && rows.any { it == "Network" }
        }
    }

    @Test fun micDetectionIgnoresAStubBuiltInMic() {
        val builtIn = android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
        assertFalse(Hardware.micAvailable(false, intArrayOf(builtIn)))
        assertFalse(Hardware.micAvailable(false, intArrayOf()))
        assertTrue(Hardware.micAvailable(true, intArrayOf()))
        assertTrue(Hardware.micAvailable(true, intArrayOf(builtIn)))
        val external = mutableListOf(
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE, android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        if (android.os.Build.VERSION.SDK_INT >= 31) external.add(android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
        for (type in external) assertTrue("type $type", Hardware.micAvailable(false, intArrayOf(builtIn, type)))
        // The Context overload delegates to the same rule.
        val declared = context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
        if (declared) assertTrue(Hardware.micAvailable(context))
    }

    /** Opt-in: set `settings put global http_proxy host:port` and pass -e expectProxy http://host:port. */
    @Test fun proxyFollowsTheGlobalSetting() {
        val expected = InstrumentationRegistry.getArguments().getString("expectProxy")
        org.junit.Assume.assumeTrue("needs a global proxy set from the shell", expected != null)
        assertEquals(expected, ProxyEnv.current(context).first)
    }

    private fun checkPrepared(result: Pair<ByteArray, String>) {
        val (bytes, mime) = result
        assertEquals("image/jpeg", mime)
        assertTrue("size ${bytes.size}", bytes.size <= 2 * 1024 * 1024)
        assertEquals(0xFF, bytes[0].toInt() and 0xFF)
        assertEquals(0xD8, bytes[1].toInt() and 0xFF)
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertTrue("long edge ${bounds.outWidth}x${bounds.outHeight}", maxOf(bounds.outWidth, bounds.outHeight) in 1..1600)
    }

    /** A 6000x4000 gray PNG streamed row by row, so small test heaps (API 24) never hold the full bitmap. */
    private fun writeBigPng(file: java.io.File) {
        val width = 6000; val height = 4000
        fun chunk(out: java.io.DataOutputStream, type: String, data: ByteArray) {
            val crc = java.util.zip.CRC32().apply { update(type.toByteArray(Charsets.US_ASCII)); update(data) }
            out.writeInt(data.size); out.write(type.toByteArray(Charsets.US_ASCII)); out.write(data); out.writeInt(crc.value.toInt())
        }
        java.io.DataOutputStream(file.outputStream().buffered()).use { out ->
            out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            val header = java.io.ByteArrayOutputStream()
            java.io.DataOutputStream(header).apply { writeInt(width); writeInt(height); write(byteArrayOf(8, 0, 0, 0, 0)) }
            chunk(out, "IHDR", header.toByteArray())
            val packed = java.io.ByteArrayOutputStream()
            val deflater = java.util.zip.DeflaterOutputStream(packed, java.util.zip.Deflater(1))
            val row = ByteArray(width + 1)
            val random = java.util.Random(7)
            for (y in 0 until height) {
                for (x in 1..width) row[x] = (((x / 40 + y / 40) * 7) + random.nextInt(2)).toByte()
                deflater.write(row)
            }
            deflater.finish()
            chunk(out, "IDAT", packed.toByteArray())
            chunk(out, "IEND", ByteArray(0))
        }
    }

    @Test fun imagePrepShrinksLargeAndConvertsHeic() {
        val png = java.io.File(context.cacheDir, "prep-test.png")
        writeBigPng(png)
        checkPrepared(ImagePrep.forMuse(context, android.net.Uri.fromFile(png)))
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            val bitmap = Modern.halfSize(png)
            val webp = java.io.File(context.cacheDir, "prep-test.webp")
            @Suppress("DEPRECATION")
            webp.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.WEBP, 90, it) }
            checkPrepared(ImagePrep.forMuse(context, android.net.Uri.fromFile(webp)))
        }
        val junk = java.io.File(context.cacheDir, "junk.png").apply { writeText("not an image") }
        try { ImagePrep.forMuse(context, android.net.Uri.fromFile(junk)); fail("expected a failure") }
        catch (e: IllegalArgumentException) { assertEquals("Can't read this image", e.message) }
    }

    @Test fun heicPhotoBecomesAShrunkenJpeg() {
        org.junit.Assume.assumeTrue("HEIC needs ImageDecoder (API 28+)", android.os.Build.VERSION.SDK_INT >= 28)
        val heic = java.io.File(context.cacheDir, "fixture.heic")
        instrumentation.context.assets.open("large.heic").use { input -> heic.outputStream().use { input.copyTo(it) } }
        checkPrepared(ImagePrep.forMuse(context, android.net.Uri.fromFile(heic)))
    }

    private class Stub(val gate: java.util.concurrent.CountDownLatch? = null) : ChatSender {
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
            sent.add(text); gate?.await(20, java.util.concurrent.TimeUnit.SECONDS)
            return org.json.JSONObject().put("ok", true).put("reply", "stub reply")
        }
        override fun upload(name: String, bytes: ByteArray, mime: String) = org.json.JSONObject().put("ok", true)
        @Volatile var historyRows: List<String> = emptyList()
        override fun history(limit: Int) = org.json.JSONObject().put("ok", true).put("messages",
            org.json.JSONArray(historyRows.map { org.json.JSONObject().put("role", "assistant").put("text", it) }))
    }

    private fun chatTexts(activity: android.app.Activity): List<String> {
        var rows = emptyList<String>()
        instrumentation.runOnMainSync { rows = texts(activity.window.decorView) }
        return rows
    }
    private fun chatView(activity: android.app.Activity, tag: String): View? {
        var v: View? = null
        instrumentation.runOnMainSync { v = activity.window.decorView.findViewWithTag(tag) }
        return v
    }

    @Test fun chatSurvivesSaveInstanceStateWhileStopped() {
        val old = ChatClient.sender; val stub = Stub()
        ChatClient.sender = stub; ChatModel.reset()
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { chatView(activity!!, "chat_send") != null }
                // What happens each time another screen (picker, recognizer) covers the activity.
                instrumentation.runOnMainSync { instrumentation.callActivityOnSaveInstanceState(activity!!, android.os.Bundle()) }
                instrumentation.runOnMainSync {
                    val box = findEdit(activity!!.window.decorView)!!
                    box.setText("[gadget test] caption")
                    activity!!.window.decorView.findViewWithTag<View>("chat_send").performClick()
                }
                eventually { chatTexts(activity!!).contains("stub reply") }
                val rows = chatTexts(activity!!)
                assertTrue(rows.any { it.contains("[gadget test] caption") })
                assertEquals(listOf("[gadget test] caption"), stub.sent.toList())
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    private fun findEdit(view: View): android.widget.EditText? {
        if (view is android.widget.EditText) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findEdit(view.getChildAt(i))?.let { return it }
        return null
    }

    @Test fun chatReplySurvivesRecreateMidSend() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val old = ChatClient.sender; val stub = Stub(gate)
        ChatClient.sender = stub; ChatModel.reset()
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { chatView(activity!!, "chat_send") != null }
                instrumentation.runOnMainSync {
                    findEdit(activity!!.window.decorView)!!.setText("[gadget test] mid-send")
                    activity!!.window.decorView.findViewWithTag<View>("chat_send").performClick()
                }
                eventually { stub.sent.size == 1 }
                assertFalse("Send is disabled in flight", chatView(activity!!, "chat_send")!!.isEnabled)
                scenario.recreate()
                scenario.onActivity { activity = it }
                eventually { chatView(activity!!, "chat_send") != null }
                assertFalse("still disabled after recreate", chatView(activity!!, "chat_send")!!.isEnabled)
                assertTrue(chatTexts(activity!!).any { it.contains("answering") })
                // A second tap must not send again.
                instrumentation.runOnMainSync { activity!!.window.decorView.findViewWithTag<View>("chat_send").performClick() }
                gate.countDown()
                eventually { chatTexts(activity!!).contains("stub reply") }
                assertEquals(1, chatTexts(activity!!).count { it == "stub reply" })
                assertEquals(1, stub.sent.size)
                eventually { chatView(activity!!, "chat_send")!!.isEnabled }
            }
        } finally { gate.countDown(); ChatClient.sender = old; ChatModel.reset() }
    }

    /** Run alone (-e class ...#defaultSenderNeedsNoEarlierChatClientCall) it is the very first use of ChatClient in the process. */
    @Test fun defaultSenderNeedsNoEarlierChatClientCall() {
        val result = ChatClient.sender.history(20)
        assertNotEquals("UninitializedPropertyAccessException", result.optString("error"))
        assertTrue(result.has("ok"))
        assertFalse(result.optBoolean("ok"))
    }

    @Test fun chatHistoryIsFetchedEachTimeThePageOpens() {
        val old = ChatClient.sender; val stub = Stub()
        stub.historyRows = listOf("history A")
        ChatClient.sender = stub; ChatModel.reset()
        try {
            androidx.test.core.app.ActivityScenario.launch<ControlActivity>(Intent(context, ControlActivity::class.java).putExtra("page", 5)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                eventually { chatTexts(activity!!).contains("history A") }
                instrumentation.runOnMainSync { activity!!.window.decorView.findViewWithTag<View>("nav_0").performClick() }
                stub.historyRows = listOf("history B")
                instrumentation.runOnMainSync { activity!!.window.decorView.findViewWithTag<View>("nav_5").performClick() }
                eventually { chatTexts(activity!!).contains("history B") }
                val rows = chatTexts(activity!!)
                assertFalse("A must be replaced, not kept", rows.contains("history A"))
                assertEquals(1, rows.count { it == "history B" })
            }
        } finally { ChatClient.sender = old; ChatModel.reset() }
    }

    @Test fun chatPageHidesDictationWithoutMic() {
        instrumentation.runOnMainSync {
            context.startActivity(Intent(context, ControlActivity::class.java).putExtra("page", 5).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        eventually { GadgetApplication.visibleActivity.get() is ControlActivity }
        val activity = GadgetApplication.visibleActivity.get()!!
        eventually {
            var found = false
            instrumentation.runOnMainSync { found = activity.window.decorView.findViewWithTag<View>("chat_send") != null }
            found
        }
        var dictate: View? = null
        instrumentation.runOnMainSync { dictate = activity.window.decorView.findViewWithTag("chat_dictate") }
        assertEquals(Hardware.micAvailable(context), dictate != null && dictate!!.visibility == View.VISIBLE)
    }

    @Test fun chatClientUsesTheReplaceableSender() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val old = ChatClient.sender
        ChatClient.sender = object : ChatSender {
            override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
                calls.incrementAndGet(); return org.json.JSONObject().put("ok", true).put("reply", "stub")
            }
            override fun upload(name: String, bytes: ByteArray, mime: String): org.json.JSONObject = org.json.JSONObject().put("ok", true)
            override fun history(limit: Int): org.json.JSONObject = org.json.JSONObject().put("ok", true).put("messages", org.json.JSONArray())
        }
        try {
            val latch = java.util.concurrent.CountDownLatch(1)
            var reply = ""
            instrumentation.runOnMainSync {
                ChatClient.send(context, "[gadget test] hi", null, null) { reply = it.optString("reply"); latch.countDown() }
            }
            assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("stub", reply); assertEquals(1, calls.get())
        } finally { ChatClient.sender = old }
    }

    private class ShareStub(val uploadReply: org.json.JSONObject = org.json.JSONObject().put("ok", true)) : ChatSender {
        val sends = java.util.concurrent.atomic.AtomicInteger()
        val uploads = java.util.concurrent.atomic.AtomicInteger()
        val texts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sessions = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val waits = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val mimes = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val imageSizes = java.util.concurrent.CopyOnWriteArrayList<Int>()
        override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
            sessions.add(sessionId); waits.add(waitS); mimes.add(mime); imageSizes.add(image?.size ?: 0)
            texts.add(text); sends.incrementAndGet(); return org.json.JSONObject().put("ok", true).put("reply", "share reply")
        }
        override fun upload(name: String, bytes: ByteArray, mime: String): org.json.JSONObject { uploads.incrementAndGet(); return uploadReply }
        override fun history(limit: Int) = org.json.JSONObject().put("ok", true).put("messages", org.json.JSONArray())
    }

    private fun <T> withShare(stub: ChatSender, intent: Intent, running: Boolean? = null, body: (android.app.Activity) -> T): T {
        val old = ChatClient.sender
        ChatClient.sender = stub; ShareModel.reset()
        val oldRunning = ShareModel.serviceRunning
        ShareModel.serviceRunning = { running ?: false }
        try {
            androidx.test.core.app.ActivityScenario.launch<ShareActivity>(intent.setClass(context, ShareActivity::class.java)).use { scenario ->
                var activity: android.app.Activity? = null
                scenario.onActivity { activity = it }
                return body(activity!!)
            }
        } finally { ChatClient.sender = old; ShareModel.reset(); ShareModel.serviceRunning = oldRunning }
    }
    private fun click(activity: android.app.Activity, tag: String) =
        instrumentation.runOnMainSync { activity.window.decorView.findViewWithTag<View>(tag).performClick() }

    @Test fun shareTextWaitsForConfirmation() {
        val stub = ShareStub()
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "[gadget test] shared words")
        withShare(stub, intent, true) { activity ->
            eventually { chatView(activity, "share_send") != null }
            Thread.sleep(3000)
            assertEquals(0, stub.sends.get()); assertEquals(0, stub.uploads.get())
            assertNotNull(chatView(activity, "share_send"))
            assertTrue(chatTexts(activity).any { it.contains("[gadget test] shared words") })
            click(activity, "share_send")
            eventually { chatTexts(activity).contains("share reply") }
            assertEquals(1, stub.sends.get())
        }
    }

    /** A content:// source owned by the test package (see TestFileProvider); the body is generated. */
    private fun sharedFile(name: String, bytes: ByteArray? = null, length: Long? = null): android.net.Uri {
        val query = if (bytes != null) "hex=" + bytes.joinToString("") { "%02x".format(it) } else "size=${length ?: 0}"
        return android.net.Uri.parse("content://ai.muse.gadgeteverywhere.test.files/$name?$query")
    }
    private fun sendIntent(type: String, stream: android.net.Uri? = null, text: String? = null) =
        Intent(Intent.ACTION_SEND).setType(type).apply {
            if (stream != null) putExtra(Intent.EXTRA_STREAM, stream)
            if (text != null) putExtra(Intent.EXTRA_TEXT, text)
        }
    private fun visibility(activity: android.app.Activity, tag: String): Int? {
        var v: Int? = null
        instrumentation.runOnMainSync { v = activity.window.decorView.findViewWithTag<View>(tag)?.visibility }
        return v
    }
    private fun enabled(activity: android.app.Activity, tag: String): Boolean {
        var v = false
        instrumentation.runOnMainSync { v = activity.window.decorView.findViewWithTag<View>(tag)?.isEnabled ?: false }
        return v
    }
    private fun waitIdle(activity: android.app.Activity) = eventually { !(activity as ShareActivity).state.busy }

    @Test fun shareOtherFileOffersSaveToMuseFiles() {
        val intent = sendIntent("application/pdf", sharedFile("doc.pdf", byteArrayOf(1, 2, 3)))
        withShare(ShareStub(), intent) { activity ->
            eventually { chatTexts(activity).contains("Save to Muse files") }
            assertFalse(chatTexts(activity).any { it.contains("Send to Muse") })
            assertTrue(chatTexts(activity).any { it.contains("doc.pdf") })
        }
    }

    @Test fun shareFileUploadsOnlyAfterTheButton() {
        val stub = ShareStub()
        withShare(stub, sendIntent("application/octet-stream", sharedFile("small.txt", "hi".toByteArray())), true) { activity ->
            eventually { chatView(activity, "share_save") != null }
            Thread.sleep(1000); assertEquals(0, stub.uploads.get())
            click(activity, "share_save")
            eventually { stub.uploads.get() == 1 }
        }
    }

    @Test fun readCappedStopsAtEightMiB() {
        val limit = 8L * 1024 * 1024
        assertEquals(limit.toInt(), ShareModel.readCapped(context, sharedFile("exact.bin", length = limit))!!.size)
        assertNull(ShareModel.readCapped(context, sharedFile("over.bin", length = limit + 1)))
        assertEquals(3, ShareModel.readCapped(context, sharedFile("tiny.bin", byteArrayOf(1, 2, 3)))!!.size)
    }

    @Test fun shareTooLargeFileNeverUploads() {
        val stub = ShareStub()
        withShare(stub, sendIntent("application/octet-stream", sharedFile("huge.bin", length = 8L * 1024 * 1024 + 1)), true) { activity ->
            eventually { enabled(activity, "share_save") }
            click(activity, "share_save")
            eventually { chatTexts(activity).contains("This file is too large (8 MB max)") }
            waitIdle(activity)
            assertEquals(0, stub.uploads.get())
        }
    }

    @Test fun shareRefusedUploadExplainsTheMuseDoesNotAcceptFiles() {
        val stub = ShareStub(org.json.JSONObject().put("ok", false).put("status", 403).put("error", "The Muse refused the upload (HTTP 403)"))
        withShare(stub, sendIntent("application/octet-stream", sharedFile("refused.bin", byteArrayOf(9))), true) { activity ->
            eventually { enabled(activity, "share_save") }
            click(activity, "share_save")
            eventually { chatTexts(activity).contains("Your Muse doesn't accept files from this device.") }
        }
    }

    @Test fun shareWithoutServiceOffersToOpenTheApp() {
        val stub = ShareStub()
        val intent = sendIntent("text/plain", text = "[gadget test] x")
        withShare(stub, intent, false) { activity ->
            eventually { visibility(activity, "share_open_app") == View.VISIBLE }
            assertEquals(View.VISIBLE, visibility(activity, "share_notice"))
            assertFalse(enabled(activity, "share_send"))
            click(activity, "share_send")
            Thread.sleep(1500); waitIdle(activity)
            assertEquals(0, stub.sends.get())
        }
        withShare(stub, intent, true) { activity ->
            eventually { enabled(activity, "share_send") }
            assertEquals(View.GONE, visibility(activity, "share_notice"))
            assertEquals(View.GONE, visibility(activity, "share_open_app"))
        }
    }

    @Test fun dpadReachesOpenTheAppWhenTheServiceIsStopped() {
        withShare(ShareStub(), sendIntent("text/plain", text = "[gadget test] x"), false) { activity ->
            eventually { visibility(activity, "share_open_app") == View.VISIBLE }
            eventually { chatView(activity, "share_caption")?.isFocused == true }
            // A real input event from the shell, as a TV remote would produce.
            eventually {
                instrumentation.uiAutomation.executeShellCommand("input keyevent 20").close()
                chatView(activity, "share_open_app")?.isFocused == true
            }
        }
    }

    @Test fun shareBadIntentsShowAnErrorInsteadOfCrashing() {
        val stub = ShareStub()
        val bad = listOf(
            sendIntent("text/plain"),
            sendIntent("text/plain", text = "   "),
            sendIntent("image/png"),
            Intent(Intent.ACTION_SEND))
        for (intent in bad) withShare(stub, intent) { activity ->
            eventually { chatTexts(activity).contains("Nothing to share was found in this request.") }
            assertNull(chatView(activity, "share_send")); assertNull(chatView(activity, "share_save"))
        }
        assertEquals(0, stub.sends.get() + stub.uploads.get())
    }

    @Test fun shareTextPlainRules() {
        val stub = ShareStub()
        // EXTRA_TEXT wins; a preview stream is ignored.
        withShare(stub, sendIntent("text/plain", sharedFile("preview.txt", byteArrayOf(1)), "[gadget test] words"), true) { activity ->
            eventually { chatView(activity, "share_send") != null }
            assertNull(chatView(activity, "share_save"))
            assertTrue(chatTexts(activity).any { it.contains("[gadget test] words") })
        }
        // Only a stream: a file.
        withShare(stub, sendIntent("text/plain", sharedFile("notes.txt", "hello".toByteArray())), true) { activity ->
            eventually { chatView(activity, "share_save") != null }
            assertNull(chatView(activity, "share_send"))
            assertTrue(chatTexts(activity).any { it.contains("notes.txt") })
            click(activity, "share_save")
            eventually { stub.uploads.get() == 1 }
        }
        assertEquals(0, stub.sends.get())
    }

    @Test fun shareRefusesPrivateAndUnresolvableSources() {
        val stub = ShareStub()
        val secret = java.io.File(context.filesDir, "musegadget/pairing-test.json").apply { parentFile!!.mkdirs(); writeText("secret") }
        try {
            val sources = listOf(
                android.net.Uri.fromFile(secret),
                android.net.Uri.parse("content://no.such.authority.example/x"),
                android.net.Uri.parse("content://ai.muse.gadgeteverywhere.androidx-startup/x"),
                android.net.Uri.parse("content://0@ai.muse.gadgeteverywhere.test.files/x"),
                android.net.Uri.parse("file://" + secret.absolutePath))
            for (uri in sources) for (type in listOf("application/pdf", "image/jpeg", "text/plain")) {
                withShare(stub, sendIntent(type, uri), true) { activity ->
                    eventually { chatTexts(activity).contains("This item can't be shared from here.") }
                    assertNull(chatView(activity, "share_send")); assertNull(chatView(activity, "share_save"))
                }
            }
            assertEquals(0, stub.sends.get() + stub.uploads.get())
        } finally { secret.delete() }
    }

    private fun launchShare(text: String) = androidx.test.core.app.ActivityScenario.launch<ShareActivity>(
        sendIntent("text/plain", text = text).setClass(context, ShareActivity::class.java))
    /** Another share in its own task, so the first one stays alive behind it (ActivityScenario would replace the task). */
    private fun launchOther(text: String, first: android.app.Activity): ShareActivity {
        instrumentation.runOnMainSync {
            context.startActivity(sendIntent("text/plain", text = text).setClass(context, ShareActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        }
        eventually { val v = GadgetApplication.visibleActivity.get(); v is ShareActivity && v !== first }
        return GadgetApplication.visibleActivity.get() as ShareActivity
    }
    private fun <T : android.app.Activity> androidx.test.core.app.ActivityScenario<T>.activity(): T {
        var a: T? = null; onActivity { a = it }; return a!!
    }
    private fun typeCaption(activity: android.app.Activity, text: String) =
        instrumentation.runOnMainSync { findEdit(activity.window.decorView)!!.setText(text) }
    private fun state(activity: android.app.Activity) = (activity as ShareActivity).state

    @Test fun anOlderSharesReplyNeverLandsOnANewerShare() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val stub = object : ChatSender {
            val sends = java.util.concurrent.atomic.AtomicInteger()
            override fun send(text: String, image: ByteArray?, mime: String?, sessionId: String?, waitS: Int): org.json.JSONObject {
                sends.incrementAndGet(); gate.await(20, java.util.concurrent.TimeUnit.SECONDS)
                return org.json.JSONObject().put("ok", true).put("reply", "reply for A")
            }
            override fun upload(name: String, bytes: ByteArray, mime: String) = org.json.JSONObject().put("ok", true)
            override fun history(limit: Int) = org.json.JSONObject().put("ok", true).put("messages", org.json.JSONArray())
        }
        val old = ChatClient.sender
        val oldRunning = ShareModel.serviceRunning
        ChatClient.sender = stub; ShareModel.reset(); ShareModel.serviceRunning = { true }
        var a: androidx.test.core.app.ActivityScenario<ShareActivity>? = null
        val others = mutableListOf<android.app.Activity>()
        try {
            a = launchShare("[gadget test] A")
            val activityA = a.activity()
            eventually { enabled(activityA, "share_send") }
            click(activityA, "share_send")
            eventually { stub.sends.get() == 1 }
            val activityB = launchOther("[gadget test] B", activityA); others.add(activityB)
            eventually { enabled(activityB, "share_send") }
            gate.countDown()
            eventually { state(activityA).done }
            assertFalse(chatTexts(activityB).contains("reply for A"))
            assertTrue("B's button must stay usable", enabled(activityB, "share_send"))
            assertFalse(state(activityB).done); assertFalse(state(activityB).busy); assertNull(state(activityB).status)
        } finally {
            gate.countDown(); instrumentation.runOnMainSync { others.forEach { it.finish() } }; a?.close()
            ChatClient.sender = old; ShareModel.serviceRunning = oldRunning
            eventually { ShareModel.size() == 0 }; ShareModel.reset()
        }
    }

    @Test fun resumingAnOlderShareShowsItsOwnStateAndCaption() {
        val stub = ShareStub()
        val old = ChatClient.sender; val oldRunning = ShareModel.serviceRunning
        ChatClient.sender = stub; ShareModel.reset(); ShareModel.serviceRunning = { true }
        var a: androidx.test.core.app.ActivityScenario<ShareActivity>? = null
        val others = mutableListOf<android.app.Activity>()
        try {
            a = launchShare("[gadget test] A text")
            val activityA = a.activity()
            eventually { enabled(activityA, "share_send") }
            typeCaption(activityA, "CA")
            val activityB = launchOther("[gadget test] B text", activityA); others.add(activityB)
            eventually { enabled(activityB, "share_send") }
            typeCaption(activityB, "CB")
            click(activityB, "share_send")
            eventually { state(activityB).done }
            assertEquals(listOf("CB\n\n[gadget test] B text"), stub.texts.toList())
            val bStatus = state(activityB).status
            // Back to A: it shows its own state, not B's, and its Send is usable.
            instrumentation.runOnMainSync { instrumentation.callActivityOnResume(activityA) }
            assertFalse(state(activityA).done)
            assertNull(state(activityA).status)
            assertTrue(enabled(activityA, "share_send"))
            assertEquals("CA", state(activityA).caption.ifEmpty { var t = ""; instrumentation.runOnMainSync { t = findEdit(activityA.window.decorView)!!.text.toString() }; t })
            click(activityA, "share_send")
            eventually { state(activityA).done }
            assertEquals(listOf("CB\n\n[gadget test] B text", "CA\n\n[gadget test] A text"), stub.texts.toList())
            // A cannot be sent twice; B was not touched.
            click(activityA, "share_send"); Thread.sleep(500)
            assertEquals(2, stub.sends.get())
            assertTrue(state(activityB).done); assertEquals(bStatus, state(activityB).status); assertEquals("CB", state(activityB).caption)
        } finally {
            instrumentation.runOnMainSync { others.forEach { it.finish() } }; a?.close()
            ChatClient.sender = old; ShareModel.serviceRunning = oldRunning
            eventually { ShareModel.size() == 0 }; ShareModel.reset()
        }
    }

    @Test fun recreatingAnOlderShareLeavesTheNewerOneAlone() {
        val stub = ShareStub()
        val old = ChatClient.sender; val oldRunning = ShareModel.serviceRunning
        ChatClient.sender = stub; ShareModel.reset(); ShareModel.serviceRunning = { true }
        var a: androidx.test.core.app.ActivityScenario<ShareActivity>? = null
        val others = mutableListOf<android.app.Activity>()
        try {
            a = launchShare("[gadget test] A text")
            val activityA = a.activity()
            eventually { enabled(activityA, "share_send") }
            typeCaption(activityA, "CA")
            val tokenA = state(activityA).token
            val activityB = launchOther("[gadget test] B text", activityA); others.add(activityB)
            eventually { enabled(activityB, "share_send") }
            click(activityB, "share_send")
            eventually { state(activityB).done }
            val bState = state(activityB); val bStatus = bState.status
            instrumentation.runOnMainSync { activityA.recreate() }
            eventually { a.activity() !== activityA }
            assertEquals(tokenA, state(a.activity()).token)
            val sizeNow = ShareModel.size()
            assertEquals(2, sizeNow)
            assertSame(bState, state(activityB)); assertTrue(bState.done); assertFalse(bState.busy); assertEquals(bStatus, bState.status)
            assertEquals(tokenA, ShareModel.entry(tokenA).token)
            assertEquals("CA", ShareModel.entry(tokenA).caption)
            assertEquals(1, stub.sends.get())
        } finally {
            instrumentation.runOnMainSync { others.forEach { it.finish() } }; a?.close()
            ChatClient.sender = old; ShareModel.serviceRunning = oldRunning
            eventually { ShareModel.size() == 0 }; ShareModel.reset()
        }
    }

    // ---- automation entry point ----
    private val replyAction = "ai.muse.gadgeteverywhere.test.REPLY"
    private val goodKey = "0123456789abcdef0123456789abcdef"

    private class Replies : android.content.BroadcastReceiver() {
        val got = java.util.concurrent.LinkedBlockingQueue<android.os.Bundle>()
        override fun onReceive(c: android.content.Context, i: Intent) { got.add(i.extras ?: android.os.Bundle()) }
    }

    private fun <T> withAutomation(enabled: Boolean, running: Boolean, stub: ChatSender, body: (Replies) -> T): T {
        val prefs = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        val oldSettings = prefs.getString("json", null)
        AppSettings.write(context, org.json.JSONObject().put("automation_api", enabled).put("automation_key", goodKey))
        val old = ChatClient.sender; val oldRunning = ShareModel.serviceRunning
        ChatClient.sender = stub; ShareModel.serviceRunning = { running }
        SendToMuseReceiver.resetLimiter()
        val replies = Replies()
        val filter = android.content.IntentFilter(replyAction)
        if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(replies, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(replies, filter)
        try { return body(replies) } finally {
            context.unregisterReceiver(replies)
            ChatClient.sender = old; ShareModel.serviceRunning = oldRunning
            SendToMuseReceiver.resetLimiter()
            prefs.edit().apply { if (oldSettings == null) remove("json") else putString("json", oldSettings) }.commit()
        }
    }

    private var replyCode = 0
    private fun broadcast(key: String?, text: String? = "[gadget test] hello", reply: PendingIntent? = null, with: (Intent) -> Unit = {}) {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val reply = reply ?: PendingIntent.getBroadcast(context, replyCode++, Intent(replyAction).setPackage(context.packageName), flags)
        val intent = Intent("ai.muse.gadgeteverywhere.action.SEND_TO_MUSE").setClass(context, SendToMuseReceiver::class.java)
        if (key != null) intent.putExtra("key", key)
        if (text != null) intent.putExtra("text", text)
        intent.putExtra("reply", reply); with(intent)
        context.sendBroadcast(intent)
    }
    private fun next(r: Replies): android.os.Bundle = r.got.poll(15, java.util.concurrent.TimeUnit.SECONDS) ?: throw AssertionError("no reply")

    @Test fun automationRejectsWhenDisabled() {
        val stub = ShareStub()
        withAutomation(false, true, stub) { r ->
            broadcast(goodKey); val b = next(r)
            assertFalse(b.getBoolean("ok")); assertEquals("Automation is off", b.getString("error")); assertEquals(0, stub.sends.get())
        }
    }

    @Test fun automationRejectsWrongKey() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            for (k in listOf("wrong", "", null)) {
                broadcast(k); val b = next(r)
                assertFalse(b.getBoolean("ok")); assertEquals("Wrong key", b.getString("error"))
                assertFalse(b.toString().contains(goodKey))
            }
            assertEquals(0, stub.sends.get())
        }
    }

    @Test fun automationForwardsAndReplies() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            broadcast(goodKey, "[gadget test] hello") { it.putExtra("session_id", "side1").putExtra("wait_s", 500) }
            val b = next(r)
            assertTrue(b.getBoolean("ok")); assertEquals("share reply", b.getString("reply"))
            assertEquals(listOf("[gadget test] hello"), stub.texts.toList())
            assertEquals("side1", stub.sessions.last()); assertEquals(120, stub.waits.last())
            broadcast(goodKey, "   "); assertEquals("No message text", next(r).getString("error"))
            assertEquals(1, stub.sends.get())
        }
    }

    @Test fun automationRateLimitsBursts() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            repeat(31) { broadcast(goodKey) }
            val replies = (0 until 31).map { next(r) }
            assertEquals(30, replies.count { it.getBoolean("ok") })
            val limited = replies.filter { !it.getBoolean("ok") }
            assertEquals(1, limited.size); assertEquals("Too many messages", limited[0].getString("error"))
            assertEquals(30, stub.sends.get())
        }
    }

    @Test fun automationWrongKeySpamDoesNotUseTheBudget() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            repeat(40) { broadcast("bad$it") }
            repeat(40) { assertEquals("Wrong key", next(r).getString("error")) }
            broadcast(goodKey); assertTrue(next(r).getBoolean("ok")); assertEquals(1, stub.sends.get())
        }
    }

    @Test fun automationFailsWhenServiceStopped() {
        val stub = ShareStub()
        withAutomation(true, false, stub) { r ->
            val before = GadgetService.lastState
            broadcast(goodKey); val b = next(r)
            assertFalse(b.getBoolean("ok")); assertEquals("Service isn't running", b.getString("error"))
            assertEquals(0, stub.sends.get()); assertEquals(before, GadgetService.lastState)
        }
    }

    @Test fun automationIgnoresNonStringExtrasWithoutCrashing() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            broadcast(null) { it.putExtra("key", 12345) }
            assertEquals("Wrong key", next(r).getString("error"))
            broadcast(goodKey) { it.putExtra("text", 7).putExtra("wait_s", "x") }
            assertEquals("No message text", next(r).getString("error"))
            broadcast(goodKey); assertTrue(next(r).getBoolean("ok")); assertEquals(1, stub.sends.get())
        }
    }

    @Test fun automationDoesNotFireNonBroadcastReplies() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 31)
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val activityReply = PendingIntent.getActivity(context, 99, Intent(context, ShareActivity::class.java).setAction("x").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
            for (k in listOf("wrong", goodKey)) broadcast(k, reply = activityReply)
            eventually { stub.sends.get() == 1 }
            Thread.sleep(3000)
            assertFalse(GadgetApplication.visibleActivity.get() is ShareActivity)
            assertNull(r.got.poll())
        }
    }

    @Test fun automationRefusesUnsafeOrBrokenImages() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            val secret = java.io.File(context.filesDir, "automation-secret.png").apply { writeText("x") }
            try {
                for (u in listOf("file://" + secret.absolutePath, "content://ai.muse.gadgeteverywhere.androidx-startup/x", "content://no.such.authority.example/x")) {
                    broadcast(goodKey) { it.putExtra("image_uri", u) }
                    val b = next(r); assertFalse(b.getBoolean("ok")); assertEquals("Can't use this image", b.getString("error"))
                }
                broadcast(goodKey) { it.putExtra("image_uri", sharedFile("junk.png", byteArrayOf(1, 2, 3)).toString()) }
                val b = next(r); assertFalse(b.getBoolean("ok")); assertEquals("Can't read this image", b.getString("error"))
                assertEquals(0, stub.sends.get())
            } finally { secret.delete() }
        }
    }

    @Test fun automationSendsAPreparedImage() {
        val stub = ShareStub()
        withAutomation(true, true, stub) { r ->
            val bmp = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
            val png = java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            broadcast(goodKey) { it.putExtra("image_uri", sharedFile("ok.png", png).toString()) }
            assertTrue(next(r).getBoolean("ok"))
            assertEquals("image/jpeg", stub.mimes.last()); assertTrue(stub.imageSizes.last() > 0)
        }
    }
}

/** API 28+ calls live here: the test runner reflects over the test class, which must load on API 24. */
@androidx.annotation.RequiresApi(28)
private object Modern {
    fun halfSize(file: java.io.File): android.graphics.Bitmap =
        android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(file)) { decoder, _, _ -> decoder.setTargetSampleSize(2) }
}
