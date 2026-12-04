package com.zouriel.asl.phone

import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import com.zouriel.asl.phone.handlers.CaptureArgs

/** What the bridge can do on the phone. New commands are registered through
 * [PhoneCommandRegistry] ([command]), not added to the socket server. */
interface PhoneBridgeActions {
    fun open(target: String): PhoneReply
    fun share(text: String?, path: String?): PhoneReply
    fun clipboardGet(): PhoneReply
    fun clipboardSet(text: String): PhoneReply
    fun battery(): PhoneReply
    fun vibrate(ms: Long): PhoneReply
    fun torch(on: Boolean): PhoneReply
    fun info(): PhoneReply
    /** `phone wifi [status|scan|on|off]` (args after "wifi"). */
    fun wifi(args: List<String>): PhoneReply
    /** `phone bt [status|paired|scan [secs]|on|off]` (args after "bt"). */
    fun bluetooth(args: List<String>): PhoneReply
    /** Sends each event (one JSON object) to [emit] until closed. May throw [PhoneError]. */
    fun events(kinds: List<String>, emit: (String) -> Unit): Closeable = Closeable { }
}

class PhoneBridgeServer(
    private val rootfs: File,
    private val actions: PhoneBridgeActions,
    private val registry: PhoneCommandRegistry,
    private val config: PhoneBridgeConfig,
) : Closeable {
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    // Commands that wait (scans, speech, recording) hold a worker; event streams never do.
    private val workers = ThreadPoolExecutor(config.maxWorkers, config.maxWorkers, 30, TimeUnit.SECONDS, LinkedBlockingQueue())
        .apply { allowCoreThreadTimeOut(true) }
    private val streams: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val tokenText = token.joinToString("") { "%02x".format(it) }

    fun start(): Int {
        if (server != null) return server!!.localPort
        val root = rootfs.toPath().toAbsolutePath().normalize()
        val bridgeDir = root.resolve(config.stateDir)
        Files.createDirectories(bridgeDir)
        setMode(bridgeDir, "rwx------")
        val bridge = bridgeDir.resolve(config.bridgeFileName)
        // 127.0.0.1 exactly, where the phone command dials. Android's
        // getLoopbackAddress() is ::1, which refused every connection.
        val socket = ServerSocket(0, 32, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        Files.write(bridge, "${socket.localPort} $tokenText\n".toByteArray(StandardCharsets.UTF_8))
        setMode(bridge, "rw-------")
        server = socket
        acceptThread = Thread {
            while (!socket.isClosed) {
                try { val client = socket.accept(); workers.execute { handleConnection(client, tokenText) } }
                catch (_: IOException) { if (!socket.isClosed) continue }
            }
        }.apply { isDaemon = true; name = "phone-bridge-accept"; start() }
        return socket.localPort
    }

    fun stop() {
        server?.close()
        server = null
        acceptThread = null
        streams.forEach { closeQuietly(it) }
        workers.shutdownNow()
    }

    override fun close() = stop()

    private fun handleConnection(socket: Socket, expected: String) {
        var handedOver = false
        try {
            socket.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
            val tokenLine = reader.readLine() ?: return
            if (!MessageDigest.isEqual(tokenLine.toByteArray(StandardCharsets.UTF_8), expected.toByteArray(StandardCharsets.UTF_8))) {
                reply(socket, "ERR bad token")
                return
            }
            val countLine = reader.readLine() ?: throw IllegalArgumentException("missing argument count")
            val count = countLine.toIntOrNull() ?: throw IllegalArgumentException("invalid argument count")
            if (count !in 1..64) throw IllegalArgumentException("invalid argument count")
            var size = tokenLine.toByteArray().size + countLine.toByteArray().size + 2
            val args = ArrayList<String>(count)
            repeat(count) {
                val encoded = reader.readLine() ?: throw IllegalArgumentException("missing argument")
                size += encoded.toByteArray(StandardCharsets.UTF_8).size + 1
                if (size > MAX_REQUEST) throw IllegalArgumentException("request too large")
                val bytes = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) {
                    throw IllegalArgumentException("invalid base64")
                }
                args += String(bytes, StandardCharsets.UTF_8)
            }
            // Events are JSON lines with or without --json.
            val command = if (args.first() == "--json") args.drop(1) else args
            if (command.firstOrNull() == "events") {
                startStream(socket, command.drop(1))
                handedOver = true
                return
            }
            val json = args.first() == "--json"
            val out = handle(command, actions, registry) { mapPath(rootfs, it) }
            // A failed command is an ERR (exit 1).
            if (out.failed) reply(socket, "ERR ${out.text.removePrefix("error: ").replace('\n', ' ')}")
            else if (out.exitCode != 0) reply(socket, "EXIT ${out.exitCode} ${(out.data as? Map<*, *>)?.get("message") ?: "command ended"}")
            else reply(socket, "OK\n${if (json) PhoneJson.encode(out.data) else out.text}")
        } catch (e: IllegalArgumentException) { tryReply(socket, "ERR ${e.message ?: "invalid request"}") }
        catch (e: PhoneError) { tryReply(socket, "ERR ${e.message}") }
        catch (e: Exception) { tryReply(socket, "ERR request failed: ${e.javaClass.simpleName}") }
        finally { if (!handedOver) closeQuietly(socket) }
    }

    /** An event stream lives on its own threads until the client goes away. */
    private fun startStream(socket: Socket, kinds: List<String>) {
        PhoneEventKinds.problem(kinds)?.let { throw IllegalArgumentException(it) }
        if (streams.size >= MAX_STREAMS) throw IllegalArgumentException("too many event streams open; close some `phone events` first")
        val queue = LinkedBlockingQueue<String>(1000)
        // A reader that falls far behind loses events rather than growing without limit.
        val subscription = actions.events(kinds) { queue.offer(it) }
        streams += socket
        val closed = AtomicBoolean(false)
        socket.soTimeout = 0
        // The client sends nothing more, so a read returns only when it hangs up.
        daemon("phone-events-watch") {
            try { val input = socket.getInputStream(); while (input.read() >= 0) { } } catch (_: IOException) { }
            closed.set(true)
        }
        daemon("phone-events") {
            try {
                val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)
                writer.write("OK\n"); writer.flush()
                while (!closed.get() && !socket.isClosed) {
                    val line = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    writer.write("$line\n"); writer.flush()
                }
            } catch (_: IOException) {
                // Ctrl-C closed the client.
            } catch (_: InterruptedException) {
            } finally {
                try { subscription.close() } finally {
                    streams -= socket
                    closeQuietly(socket)
                }
            }
        }
    }

    private fun daemon(name: String, block: () -> Unit) {
        Thread(block, name).apply { isDaemon = true }.start()
    }

    private fun closeQuietly(socket: Socket) {
        try { socket.close() } catch (_: IOException) { }
    }

    private fun tryReply(socket: Socket, text: String) {
        try { reply(socket, text) } catch (_: IOException) { }
    }

    private fun reply(socket: Socket, text: String) {
        OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8).use { it.write(if (text.endsWith("\n")) text else "$text\n"); it.flush() }
    }

    companion object {
        private const val MAX_REQUEST = 1024 * 1024
        private const val MAX_STREAMS = 16

        /** [args] without `--json`. */
        fun handle(args: List<String>, command: PhoneBridgeActions, registry: PhoneCommandRegistry, mapPath: (String) -> String): PhoneReply {
            if (args.isEmpty()) throw IllegalArgumentException(usage())
            return when (args[0]) {
                "open" -> if (args.size == 2) command.open(if (isUrl(args[1])) args[1] else mapPath(args[1])) else bad()
                "share" -> when {
                    args.size == 2 -> command.share(args[1], null)
                    args.size == 3 && args[1] == "--file" -> command.share(null, mapPath(args[2]))
                    else -> bad()
                }
                "clip" -> when {
                    args.size == 1 -> command.clipboardGet()
                    args.size == 3 && args[1] == "set" -> command.clipboardSet(args[2])
                    else -> bad()
                }
                "battery" -> if (args.size == 1) command.battery() else bad()
                "vibrate" -> if (args.size <= 2) command.vibrate(args.getOrElse(1) { "200" }.toLongOrNull()?.coerceIn(1, 5000) ?: bad()) else bad()
                "torch" -> if (args.size == 2 && args[1] in listOf("on", "off")) command.torch(args[1] == "on") else bad()
                "info" -> if (args.size == 1) command.info() else bad()
                "wifi" -> if (args.size == 1 || (args.size == 2 && args[1] in listOf("status", "scan", "on", "off"))) command.wifi(args.drop(1)) else bad()
                "bt", "bluetooth" -> when {
                    args.size == 1 || (args.size == 2 && args[1] in listOf("status", "paired", "scan", "on", "off")) -> command.bluetooth(args.drop(1))
                    args.size == 3 && args[1] == "scan" && args[2].toIntOrNull() != null -> command.bluetooth(args.drop(1))
                    else -> bad()
                }
                "help" -> PhoneReply(usage(), mapOf("usage" to usage()))
                // The file they write is named inside Arch, as the last argument.
                "photo", "record" -> {
                    val problem = CaptureArgs.problem(args)
                    if (problem != null) PhoneReply.fail(problem)
                    else registry.dispatch(args.dropLast(1) + mapPath(args.last())) ?: unknown(args[0])
                }
                "ask" -> registry.dispatch(mapAskImage(args, mapPath)) ?: unknown(args[0])
                "screenshot" -> registry.dispatch(mapScreenshotPath(args, mapPath)) ?: unknown(args[0])
                else -> registry.dispatch(args) ?: unknown(args[0])
            }
        }

        private fun mapAskImage(args: List<String>, mapPath: (String) -> String): List<String> {
            val imageAt = args.indexOf("--image") + 1
            if (imageAt == 0 || imageAt >= args.size || args[imageAt].startsWith("content://")) return args
            return args.toMutableList().also { it[imageAt] = mapPath(it[imageAt]) }
        }

        private fun mapScreenshotPath(args: List<String>, mapPath: (String) -> String): List<String> {
            var expectsScale = false
            args.drop(1).forEachIndexed { offset, arg ->
                val index = offset + 1
                if (expectsScale) { expectsScale = false; return@forEachIndexed }
                if (arg == "--scale") { expectsScale = true; return@forEachIndexed }
                if (arg != "--hide-bubble") return args.toMutableList().also { it[index] = mapPath(arg) }
            }
            return args
        }

        private fun bad(): Nothing = throw IllegalArgumentException(usage())
        private fun unknown(name: String): Nothing = throw IllegalArgumentException("unknown command '$name'")
        fun usage() = "usage: phone [--json] <command> (see: phone help) | ask <question> [--image path-or-uri|--images path...|--images-from-gallery n] [--options A,B,C|--text|--auth] [--timeout sec] | screenshot [path] [--scale 0.1-1] [--hide-bubble] | pick-photo | gallery [n] [--since days] [--screenshots|--camera] | lockscreen <path-or-content-uri> | open <url-or-path> | share <text>|--file <path> | clip [set <text>] | battery | vibrate [ms] | torch on|off | info | wifi [status|scan|on|off] | bt [status|paired|scan [secs]|on|off] | events [kind...]"
        private fun isUrl(value: String) = Regex("(?i)^(https?|mailto|tel|geo|sms):").containsMatchIn(value)

        /** A path inside Arch -> the real file: /sdcard and /storage are the phone's, the rest is under [rootfs]. */
        fun mapPath(rootfs: File, guest: String): String {
            val p = Paths.get(guest)
            if (!p.isAbsolute) throw IllegalArgumentException("path must be absolute")
            val normalized = p.normalize()
            val externalRoot: Path? = when {
                p == Paths.get("/sdcard") || p.startsWith(Paths.get("/sdcard")) -> Paths.get("/storage/emulated/0")
                p == Paths.get("/storage") || p.startsWith(Paths.get("/storage")) -> Paths.get("/storage")
                else -> null
            }
            val base = externalRoot ?: rootfs.toPath().toAbsolutePath().normalize()
            val mapped = if (externalRoot != null) {
                val guestRoot = if (p == Paths.get("/sdcard") || p.startsWith(Paths.get("/sdcard"))) Paths.get("/sdcard") else Paths.get("/storage")
                base.resolve(p.toString().removePrefix(guestRoot.toString()).removePrefix("/"))
            } else base.resolve(normalized.toString().removePrefix("/"))
            if (mapped.normalize() != base && !mapped.normalize().startsWith(base)) throw IllegalArgumentException("path escapes allowed root")
            return mapped.normalize().toString()
        }

        private fun setMode(path: Path, mode: String) {
            try { Files.setPosixFilePermissions(path, mode.mapIndexedNotNull { i, c -> if (c == '-') null else PosixFilePermission.values()[i] }.toSet()) } catch (_: Exception) {
                path.toFile().setReadable(true, true); path.toFile().setWritable(true, true); path.toFile().setExecutable(true, true)
            }
        }
    }
}

data class PhoneBridgeConfig(
    val stateDir: String,
    val bridgeFileName: String = "bridge",
    val maxWorkers: Int = 24,
)
