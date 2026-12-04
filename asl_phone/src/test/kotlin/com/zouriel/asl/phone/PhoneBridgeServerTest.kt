package com.zouriel.asl.phone

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Socket
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class PhoneBridgeServerTest {
    private val stateDir = "etc/terminal" + "-launcher"
    private lateinit var root: File
    private lateinit var actions: RecordingActions
    private lateinit var server: PhoneBridgeServer
    private lateinit var script: File

    @Before fun setUp() {
        root = Files.createTempDirectory("phone-rootfs").toFile()
        actions = RecordingActions()
        server = PhoneBridgeServer(root, actions, actions.registry, PhoneBridgeConfig(stateDir))
        server.start()
        var here = File(System.getProperty("user.dir")).absoluteFile
        while (!File(here, "android/app/src/main/assets/rootfs-overlay/usr/local/bin/phone").isFile && here.parentFile != null) here = here.parentFile
        script = File(here, "android/app/src/main/assets/rootfs-overlay/usr/local/bin/phone")
        check(script.isFile) { script }
    }

    @After fun tearDown() { server.close(); root.deleteRecursively() }

    @Test fun bridgeFileHasPortTokenAndPrivateMode() {
        val bridge = File(root, "$stateDir/bridge")
        val parts = bridge.readText().trim().split(" ")
        assertEquals(2, parts.size); assertTrue(parts[0].toInt() > 0); assertTrue(parts[1].matches(Regex("[0-9a-f]{64}")))
        val mode = Files.getPosixFilePermissions(bridge.toPath())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), mode)
    }

    @Test fun scriptCoversDispatchAndUnicodeNewlines() {
        assertEquals("clipboard", invoke("clip").out)
        assertEquals("copied", invoke("clip", "set", "ignored").out)
        assertEquals("copied", invoke("clip", "set", stdin = "hi\n").out)
        assertEquals("opened", invoke("open", "https://example.test/✓").out)
        assertEquals("notified", invoke("notify", "T\nitle", "hello\n世界").out)
        assertEquals("84% charging", invoke("battery").out)
        assertEquals("vibrated", invoke("vibrate").out)
        assertEquals("torch on", invoke("torch", "on").out)
        assertEquals("Pixel, Android 14, arm64-v8a", invoke("info").out)
    }

    @Test fun jsonIsRealJsonForEveryKindOfAnswer() {
        assertEquals(84, JSONObject(invoke("--json", "battery").out).getInt("level"))
        assertEquals("clipboard", JSONObject(invoke("--json", "clip").out).getString("text"))
        assertTrue(JSONObject(invoke("--json", "torch", "on").out).getBoolean("ok"))
        assertTrue(JSONObject(invoke("--json", "help").out).getString("usage").startsWith("usage: phone"))
        // Lists are arrays of objects, not text wrapped in a string.
        val contacts = JSONArray(invoke("--json", "contacts").out)
        assertEquals("Test Contact \"T\"", contacts.getJSONObject(0).getString("name"))
        assertEquals("+15550100", contacts.getJSONObject(0).getJSONArray("numbers").getString(0))
        val notif = JSONArray(invoke("--json", "notif", "list").out).getJSONObject(0)
        assertEquals(true, notif.getJSONArray("actions").getJSONObject(0).getBoolean("reply"))
        val screen = JSONObject(invoke("--json", "screen").out)
        assertEquals(true, screen.getJSONArray("nodes").getJSONObject(0).getBoolean("clickable"))
        // Without --json the same commands are plain lines for a person.
        assertEquals("Test Contact \"T\"  +15550100", invoke("contacts").out)
        assertTrue(invoke("notif").out.startsWith("Chat: Ann | hi"))
        assertTrue(invoke("screen").out.startsWith("app: com.example\n[tap]"))
    }

    @Test fun commandErrorsExitOneAndNameThePermission() {
        val denied = invoke("--json", "location")
        assertEquals(1, denied.code)
        assertEquals("", denied.out)
        assertTrue(denied.err, denied.err.contains("run: permissions location"))
        val refused = invoke("calllog")
        assertTrue(refused.err, refused.err.contains("permissions call log"))
    }

    @Test fun phoneLessonsMapLabelsPreferExistingFirstWordAndExpire() {
        val home = Files.createTempDirectory("phone-lessons-home").toFile()
        try {
            File(home, "phone-lessons").mkdirs()
            File(home, "phone-lessons/bml.md").apply {
                writeText("existing")
                setLastModified(1)
            }
            val driven = invokeWithHome(home, "screen", "tap", "1", "2")
            assertEquals(0, driven.code)
            val pending = File(home, ".cache/phone-lessons-pending")
            assertTrue(pending.readText(), pending.readText().contains("mv.com.bml.mib\tBML Mobile\t"))
            assertTrue(pending.readText(), pending.readText().endsWith("\tbml.md\n"))
            val firstPending = pending.readText()
            pending.appendText("other.pkg\tOther App\t${System.currentTimeMillis() / 1000}\tother.md\n")
            val launched = invokeWithHome(home, "launch", "mv.com.bml.mib")
            assertTrue(launched.err, !launched.err.contains("lesson: you drove BML Mobile"))
            assertTrue(launched.err, launched.err.contains("lesson: you drove Other App"))
            assertTrue(pending.readText(), pending.readText().startsWith(firstPending))
            assertTrue(invokeWithHome(home, "lessons").out.contains("BML Mobile\t~/phone-lessons/bml.md\tmissing"))

            pending.writeText("old.pkg\tOld App\t1\told-app.md\n")
            assertEquals("no pending app lessons", invokeWithHome(home, "lessons").out)
            assertTrue(!pending.exists() || pending.readText().isEmpty())
        } finally { home.deleteRecursively() }
    }

    @Test fun completingLessonBeforeHomeDoesNotRemindOrRemainPending() {
        val home = Files.createTempDirectory("phone-lessons-home").toFile()
        try {
            File(home, "phone-lessons/bml.md").apply { parentFile.mkdirs(); writeText("") }
            assertEquals(0, invokeWithHome(home, "launch", "mv.com.bml.mib").code)
            val lesson = File(home, "phone-lessons/bml.md")
            lesson.writeText("what worked")

            val homeKey = invokeWithHome(home, "screen", "key", "home")
            assertTrue(homeKey.err, !homeKey.err.contains("lesson:"))
            assertEquals("no pending app lessons", invokeWithHome(home, "lessons").out)
        } finally { home.deleteRecursively() }
    }

    @Test fun photoAndRecordPathsAreMadeAbsoluteAndMapped() {
        assertEquals(0, invoke("photo", "shot.jpg").code)
        assertEquals(0, invoke("--json", "photo", "front", "/sdcard/s.jpg").code)
        assertEquals(0, invoke("record", "3", "a.m4a").code)
        val here = File(System.getProperty("user.dir")).canonicalPath.removePrefix("/")
        val base = root.toPath().toAbsolutePath().normalize().toString()
        assertEquals(
            listOf("photo|$base/$here/shot.jpg", "photo|front|/storage/emulated/0/s.jpg", "record|3|$base/$here/a.m4a"),
            actions.calls.filter { it.startsWith("photo") || it.startsWith("record") },
        )
        for (bad in listOf(arrayOf("photo", "back"), arrayOf("record", "0", "a.m4a"), arrayOf("record", "a.m4a"))) {
            val r = invoke(*bad)
            assertEquals(bad.toList().toString(), 1, r.code)
            assertTrue(r.err, r.err.contains("usage: phone ${bad[0]}"))
        }
    }

    @Test fun anEventStreamSeesWhatIsEmitted() {
        val p = stream("--json", "events", "sms")
        try {
            await("subscribed") { actions.hub.subscriberCount == 1 }
            actions.hub.emit("notification", mapOf("key" to "not asked for"))
            actions.hub.emit("sms", mapOf("from" to "123", "text" to "hello\nthere"))
            val line = JSONObject(readLine(p))
            assertEquals("sms", line.getString("kind"))
            assertEquals("hello\nthere", line.getString("text"))
        } finally {
            p.destroyForcibly()
        }
    }

    @Test fun stoppingTheScriptUnsubscribesEvenWithNothingToSend() {
        val p = stream("events", "notification")
        await("subscribed") { actions.hub.subscriberCount == 1 }
        p.destroyForcibly()
        await("unsubscribed after the client went away") { actions.hub.subscriberCount == 0 }
    }

    @Test fun openStreamsDoNotUseUpTheWorkersOtherRequestsNeed() {
        val other = Files.createTempDirectory("phone-rootfs3").toFile()
        val fake = RecordingActions()
        val small = PhoneBridgeServer(other, fake, fake.registry, PhoneBridgeConfig(stateDir, maxWorkers = 2))
        val sockets = mutableListOf<Socket>()
        try {
            val port = small.start()
            val token = File(other, "$stateDir/bridge").readText().trim().split(" ")[1]
            fun request(vararg args: String): Socket = Socket("127.0.0.1", port).also { s ->
                s.soTimeout = 3000
                val body = args.joinToString("") { Base64.getEncoder().encodeToString(it.toByteArray()) + "\n" }
                s.getOutputStream().write("$token\n${args.size}\n$body".toByteArray())
            }
            repeat(4) {
                sockets += request("events")
                assertEquals("OK", sockets.last().getInputStream().bufferedReader().readLine())
            }
            repeat(5) {
                request("battery").use { s -> assertEquals("OK\n84% charging\n", s.getInputStream().bufferedReader().readText()) }
            }
            assertEquals(4, fake.hub.subscriberCount)
            sockets.forEach { it.close() }
            await("all four unsubscribed") { fake.hub.subscriberCount == 0 }
        } finally {
            sockets.forEach { it.close() }
            small.stop()
            other.deleteRecursively()
        }
    }

    @Test fun unknownEventKindsAreRefused() {
        val r = invoke("events", "weather")
        assertEquals(1, r.code)
        assertTrue(r.err, r.err.contains("unknown event 'weather'"))
        assertEquals(0, actions.hub.subscriberCount)
    }

    private fun stream(vararg args: String): Process = ProcessBuilder("/bin/bash", script.absolutePath, *args)
        .apply { environment()["PHONE_BRIDGE_FILE"] = File(root, "$stateDir/bridge").path }
        .start()

    private fun readLine(p: Process): String {
        val result = CompletableFuture.supplyAsync { p.inputStream.bufferedReader().readLine() }
        return result.get(5, TimeUnit.SECONDS)
    }

    private fun await(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 4000
        while (!done()) {
            assertTrue("timed out: $what", System.currentTimeMillis() < until)
            Thread.sleep(20)
        }
    }

    @Test fun relativeAndMappedPathsAreSafe() {
        val relative = invoke("open", "../file.txt")
        assertEquals("opened", relative.out)
        assertTrue(actions.calls.any { it.startsWith("open:/") })
        assertEquals("opened", invoke("open", "/sdcard/a.txt").out)
        assertEquals("opened", invoke("open", "/storage/emulated/0/a.txt").out)
    }

    @Test fun protocolErrorsAndFriendlyLocalHelp() {
        val bad = invoke("does-not-exist")
        assertEquals(1, bad.code); assertTrue(bad.err.contains("unknown command"))
        val help = ProcessBuilder("/bin/bash", script.absolutePath, "help").start().let { p -> p.waitFor(3, TimeUnit.SECONDS); p }
        assertEquals(0, help.exitValue()); assertTrue(help.inputStream.bufferedReader().readText().contains("Usage:"))
        val bridge = File(root, "$stateDir/bridge"); val original = bridge.readText(); bridge.writeText("${original.substringBefore(' ')} ${"0".repeat(64)}\n")
        val wrong = invoke("battery"); assertEquals(1, wrong.code); assertTrue(wrong.err.contains("bad token")); bridge.writeText(original)
    }

    @Test fun missingBridgeIsFriendly() {
        val p = ProcessBuilder("/bin/bash", script.absolutePath, "battery").environment().let { env -> env["PHONE_BRIDGE_FILE"] = File(root, "missing").path; ProcessBuilder("/bin/bash", script.absolutePath, "battery").apply { environment().putAll(env) }.start() }
        p.waitFor(3, TimeUnit.SECONDS); assertEquals(1, p.exitValue()); assertTrue(p.errorStream.bufferedReader().readText().contains("launcher is not running"))
    }

    @Test fun protocolGuardsRejectMalformedBase64OversizeAndEscape() {
        val parts = File(root, "$stateDir/bridge").readText().trim().split(" ")
        fun request(body: String): String = Socket("127.0.0.1", parts[0].toInt()).use { s ->
            s.getOutputStream().bufferedWriter().let { it.write("${parts[1]}\n$body"); it.flush(); s.shutdownOutput() }
            s.getInputStream().bufferedReader().readLine()
        }
        assertTrue(request("1\nnot-base64!\n").contains("invalid base64"))
        assertTrue(request("1\n${"A".repeat(1_100_000)}\n").contains("request too large"))
    }

    @Test fun realPathMappingKeepsInsideItsRoot() {
        val base = root.toPath().toAbsolutePath().normalize().toString()
        assertEquals("/storage/emulated/0/Download/a.pdf", PhoneBridgeServer.mapPath(root, "/sdcard/Download/a.pdf"))
        assertEquals("/storage/emulated/0/a.txt", PhoneBridgeServer.mapPath(root, "/storage/emulated/0/a.txt"))
        assertEquals("$base/root/notes.md", PhoneBridgeServer.mapPath(root, "/root/notes.md"))
        // ".." at the guest root stays inside Arch.
        assertEquals("$base/etc/passwd", PhoneBridgeServer.mapPath(root, "/root/../../../etc/passwd"))
        for (escape in listOf("/sdcard/../../data/data/x", "/storage/../data")) {
            try {
                PhoneBridgeServer.mapPath(root, escape)
                throw AssertionError("accepted $escape")
            } catch (e: IllegalArgumentException) { assertTrue(e.message!!, e.message!!.contains("escapes")) }
        }
    }

    @Test fun stdinGoesToTheClipboardAsIs() {
        assertEquals("copied", invoke("clip", "set", stdin = "hello\nworld\n").out)
        assertTrue(actions.calls.toString(), actions.calls.contains("clip:hello\nworld"))
        assertEquals(0, invoke("--json", "clip", "set", stdin = "piped").code)
        assertTrue(actions.calls.toString(), actions.calls.contains("clip:piped"))
    }

    @Test fun aFailedActionExitsWithAnError() {
        val failing = object : PhoneBridgeActions by actions {
            override fun torch(on: Boolean) = PhoneReply.fail("no flash camera")
        }
        val other = Files.createTempDirectory("phone-rootfs2").toFile()
        val s2 = PhoneBridgeServer(other, failing, actions.registry, PhoneBridgeConfig(stateDir))
        try {
            s2.start()
            val p = ProcessBuilder("/bin/bash", script.absolutePath, "torch", "on")
                .apply { environment()["PHONE_BRIDGE_FILE"] = File(other, "$stateDir/bridge").path }.start()
            p.outputStream.close()
            p.waitFor(5, TimeUnit.SECONDS)
            assertEquals(1, p.exitValue())
            assertTrue(p.errorStream.bufferedReader().readText().contains("phone: no flash camera"))
        } finally {
            s2.stop(); other.deleteRecursively()
        }
    }

    @Test fun commandSpecificExitStatusReachesTheClient() {
        val custom = object : PhoneCommandHandler {
            override val names = setOf("wait")
            override fun handle(args: List<String>) = PhoneReply.exit(2, "timed out")
        }
        val other = Files.createTempDirectory("phone-rootfs-exit").toFile()
        val s2 = PhoneBridgeServer(other, actions, PhoneCommandRegistry(listOf(custom)), PhoneBridgeConfig(stateDir))
        try {
            s2.start()
            val bridge = File(other, "$stateDir/bridge")
            val p = ProcessBuilder("/bin/bash", script.absolutePath, "wait")
                .apply { environment()["PHONE_BRIDGE_FILE"] = bridge.path }.start()
            p.outputStream.close(); p.waitFor(5, TimeUnit.SECONDS)
            assertEquals(2, p.exitValue())
            assertEquals("", p.inputStream.bufferedReader().readText())
            assertTrue(p.errorStream.bufferedReader().readText().contains("timed out"))
        } finally {
            s2.stop(); other.deleteRecursively()
        }
    }

    private fun invoke(vararg args: String, stdin: String? = null): Result {
        val bridge = File(root, "$stateDir/bridge")
        val p = ProcessBuilder("/bin/bash", script.absolutePath, *args).apply { environment()["PHONE_BRIDGE_FILE"] = bridge.path }.start()
        if (stdin != null) p.outputStream.bufferedWriter().use { it.write(stdin) } else p.outputStream.close()
        p.waitFor(5, TimeUnit.SECONDS)
        return Result(p.exitValue(), p.inputStream.bufferedReader().readText().trimEnd(), p.errorStream.bufferedReader().readText())
    }

    private fun invokeWithHome(home: File, vararg args: String): Result {
        val bridge = File(root, "$stateDir/bridge")
        val p = ProcessBuilder("/bin/bash", script.absolutePath, *args).apply {
            environment()["PHONE_BRIDGE_FILE"] = bridge.path
            environment()["PHONE_LESSONS_HOME"] = home.path
        }.start()
        p.outputStream.close(); p.waitFor(5, TimeUnit.SECONDS)
        return Result(p.exitValue(), p.inputStream.bufferedReader().readText().trimEnd(), p.errorStream.bufferedReader().readText())
    }
    data class Result(val code: Int, val out: String, val err: String)

    companion object {
        fun mapFor(root: File, path: String): String = when {
            path == "/sdcard" || path.startsWith("/sdcard/") -> "/storage/emulated/0" + path.removePrefix("/sdcard")
            path == "/storage" || path.startsWith("/storage/") -> path
            else -> File(root, path.removePrefix("/")).canonicalPath
        }
    }
    open class RecordingActions : PhoneBridgeActions {
        val calls = CopyOnWriteArrayList<String>()
        val hub = PhoneEventHub()
        private fun said(call: String?, message: String): PhoneReply {
            if (call != null) calls.add(call)
            return PhoneReply.done(message)
        }
        override fun open(target: String) = said("open:$target", "opened")
        override fun share(text: String?, path: String?) = said(null, "shared")
        override fun wifi(args: List<String>) = said("wifi:${args.joinToString(",")}", "wifi: connected")
        override fun bluetooth(args: List<String>) = said("bt:${args.joinToString(",")}", "bluetooth: on")
        override fun clipboardGet() = PhoneReply("clipboard", mapOf("text" to "clipboard"))
        override fun clipboardSet(text: String) = said("clip:$text", "copied")
        override fun battery() = PhoneReply("84% charging", mapOf("level" to 84, "charging" to true))
        override fun vibrate(ms: Long) = said(null, "vibrated")
        override fun torch(on: Boolean) = said(null, "torch ${if (on) "on" else "off"}")
        override fun info() = PhoneReply("Pixel, Android 14, arm64-v8a", mapOf("model" to "Pixel"))
        override fun events(kinds: List<String>, emit: (String) -> Unit) = hub.subscribe(kinds, emit)

        // The real registry and the real text builders, with made-up phone data.
        val registry = PhoneCommandRegistry(
            listOf(
                object : PhoneCommandHandler {
                    override val names = setOf("launch", "notify", "notif", "contacts", "screen", "photo", "record", "location", "calllog")
                    override fun handle(args: List<String>): PhoneReply = when (args[0]) {
                        "launch" -> PhoneReply.done("launched")
                        "notify" -> PhoneReply.done("notified")
                        "notif" -> PhoneReply("Chat: Ann | hi", listOf(mapOf("actions" to listOf(mapOf("reply" to true)))))
                        "contacts" -> PhoneReply("Test Contact \"T\"  +15550100", listOf(mapOf("name" to "Test Contact \"T\"", "numbers" to listOf("+15550100"))))
                        "screen" -> when (args.getOrNull(1)) {
                            "app" -> PhoneReply("mv.com.bml.mib", mapOf("package" to "mv.com.bml.mib", "label" to "BML Mobile"))
                            else -> PhoneReply("app: com.example\n[tap]", mapOf("nodes" to listOf(mapOf("clickable" to true))))
                        }
                        "location" -> phoneFail(needsPermission("location", "location"))
                        "calllog" -> throw SecurityException("denied by Android")
                        else -> said(args.joinToString("|"), "saved")
                    }
                },
            ),
        )
    }
}
