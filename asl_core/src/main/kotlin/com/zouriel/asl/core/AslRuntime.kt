package com.zouriel.asl.core

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/** Host-defined names, paths, and integration behavior for one rootfs. */
data class AslConfig(
    val hostPackageName: String,
    val rootfsDirName: String,
    val installMarkerName: String,
    val loginProgram: String,
    val installCheckPaths: List<String>,
    val execProgram: String,
    val runtimeStateDir: String,
    val packageRepoUrl: String?,
    /** SharedPreferences file used by the host's keep-awake setting. */
    val keepAlivePrefsName: String,
    val notification: KeepAliveNotificationConfig,
    val overlayAssetDirectory: String? = null,
    val userAgent: String = "ASL",
)

/** Configuration for the foreground notification used to keep sessions alive. */
data class KeepAliveNotificationConfig(
    val channelId: String,
    val channelName: String,
    val channelDescription: String,
    val notificationId: Int,
    val title: (sessionCount: Int) -> String,
    val text: (keepAwake: Boolean) -> String,
    val wakeActionLabel: (keepAwake: Boolean) -> String,
    val specialUseSubtype: String,
    val smallIconResId: Int,
    val launchIntent: (Context) -> Intent,
)

/** Fully resolved host process invocation for a guest command. */
data class AslCommand(
    val executable: String,
    val arguments: List<String>,
    val environment: Map<String, String>,
    val workingDirectory: String,
)

/** Progress reported while a rootfs is installed. */
sealed interface InstallProgress {
    data object Downloading : InstallProgress
    data class DownloadPercent(val percent: Int) : InstallProgress
    data object Extracting : InstallProgress
    data class ExtractPercent(val percent: Int) : InstallProgress
    data object Preparing : InstallProgress
    data object Complete : InstallProgress
    data class Failed(val message: String) : InstallProgress
}

/** Download location and expected SHA-256 of a rootfs archive. */
data class RootfsSource(val url: URL, val sha256: String)

/** Android-hosted proot runtime. Host-specific scripts and names live in [AslConfig]. */
class AslRuntime private constructor(private val context: Context, val config: AslConfig) {
    /** The configured rootfs location in the app's private files directory. */
    val rootfs: File get() = AslRuntimeFiles.rootfs(context.filesDir, config)
    private val cacheDir get() = context.cacheDir
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** Reports whether this runtime's configured rootfs is ready for use. */
    fun isInstalled(): Boolean = AslRuntimeFiles.installed(context.filesDir, config)

    /** Downloads, verifies, extracts, and prepares a rootfs. */
    @Synchronized
    fun install(source: RootfsSource, progress: (InstallProgress) -> Unit = {}) {
        val archive = File(cacheDir, "${config.rootfsDirName}-rootfs.tar.xz")
        try {
            require(source.sha256.matches(Regex("[0-9a-fA-F]{64}"))) { "SHA-256 is invalid" }
            progress(InstallProgress.Downloading)
            download(source.url, archive) { progress(InstallProgress.DownloadPercent(it)) }
            verifySha256(archive, source.sha256)
            progress(InstallProgress.Extracting)
            val staging = File(context.filesDir, "${config.rootfsDirName}-staging")
            AslRuntimeFiles.deleteTree(staging)
            var last = -1
            RootfsExtractor().extract(archive, staging) { fraction ->
                val percent = (fraction * 100).toInt().coerceIn(0, 100)
                if (percent != last) {
                    last = percent
                    progress(InstallProgress.ExtractPercent(percent))
                }
            }
            archive.delete()
            AslRuntimeFiles.deleteTree(rootfs)
            check(staging.renameTo(rootfs)) { "could not move the new system into place" }
            progress(InstallProgress.Preparing)
            prepare()
            File(rootfs, config.installMarkerName).writeText("ok\n")
            progress(InstallProgress.Complete)
        } catch (t: Throwable) {
            archive.delete()
            val message = (t.message ?: t.javaClass.simpleName).replace('\n', ' ').take(240)
            progress(InstallProgress.Failed(message))
            throw t
        }
    }

    /** Returns the command that starts the configured login program. */
    fun shellCommand(cwd: String? = null): AslCommand {
        prepare()
        return AslRuntimeFiles.command(
            filesDir = context.filesDir,
            nativeLibDir = File(context.applicationInfo.nativeLibraryDir),
            cacheDir = cacheDir,
            config = config,
            cwd = cwd,
        )
    }

    /** Returns the command that executes [argv], or null when the rootfs is unavailable. */
    fun execCommand(argv: List<String>, cwd: String? = null): AslCommand? {
        if (argv.isEmpty() || !rootfs.isDirectory) {
            return null
        }
        prepare()
        return AslRuntimeFiles.command(
            filesDir = context.filesDir,
            nativeLibDir = File(context.applicationInfo.nativeLibraryDir),
            cacheDir = cacheDir,
            config = config,
            cwd = cwd,
            program = listOf(config.execProgram) + argv,
        )
    }

    /** Prepares mutable runtime files in the configured rootfs. */
    fun prepare() {
        if (!rootfs.isDirectory) {
            return
        }
        AslRuntimeFiles.prepare(
            context.filesDir, cacheDir, dnsServers(), overlayAssets(), config,
            device = "Android ${Build.VERSION.RELEASE} (${Build.MODEL})",
            uptimeSeconds = SystemClock.elapsedRealtime() / 1000,
        )
        watchNetworkForDns()
    }

    /** Starts, updates, or stops the configured foreground keep-alive service. */
    fun setActiveSessions(count: Int): Boolean = try {
        AslKeepAliveService.update(context, config, count)
        true
    } catch (_: Throwable) {
        false
    }

    /** Stops runtime-owned listeners and releases their host resources. */
    fun close() {
        val callback = networkCallback ?: return
        try {
            context.getSystemService(ConnectivityManager::class.java)
                .unregisterNetworkCallback(callback)
        } catch (_: Throwable) {
        }
        networkCallback = null
    }

    private fun watchNetworkForDns() {
        if (networkCallback != null) {
            return
        }
        synchronized(this) {
            if (networkCallback != null) {
                return
            }
            try {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onLinkPropertiesChanged(
                        network: Network,
                        properties: LinkProperties,
                    ) = writeDnsSafely()

                    override fun onAvailable(network: Network) = writeDnsSafely()
                }
                cm.registerDefaultNetworkCallback(callback)
                networkCallback = callback
            } catch (_: Throwable) {
            }
        }
    }

    private fun writeDnsSafely() {
        try {
            AslRuntimeFiles.writeDns(context.filesDir, dnsServers(), config)
        } catch (_: Throwable) {
        }
    }

    private fun dnsServers(): List<String> = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.getLinkProperties(cm.activeNetwork)?.dnsServers
            ?.mapNotNull { it.hostAddress?.substringBefore('%') }
            .orEmpty()
    } catch (_: Throwable) {
        emptyList()
    }

    private fun overlayAssets(): Map<String, ByteArray> {
        val base = config.overlayAssetDirectory ?: return emptyMap()
        val out = linkedMapOf<String, ByteArray>()
        fun walk(dir: String) {
            val names = context.assets.list(dir) ?: return
            for (name in names) {
                val path = "$dir/$name"
                val children = context.assets.list(path)
                if (children != null && children.isNotEmpty()) {
                    walk(path)
                } else {
                    out[path.removePrefix("$base/")] = context.assets.open(path).use { it.readBytes() }
                }
            }
        }
        walk(base)
        return out
    }

    private fun download(url: URL, destination: File, progress: (Int) -> Unit) {
        val connection = (url.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", config.userAgent)
        }
        try {
            connection.connect()
            check(connection.responseCode in 200..299) {
                "bootstrap download HTTP ${connection.responseCode}"
            }
            val total = connection.contentLengthLong
            var received = 0L
            var last = -1
            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) {
                            break
                        }
                        output.write(buffer, 0, count)
                        received += count
                        if (total > 0) {
                            val next = ((received * 100) / total).toInt().coerceIn(0, 100)
                            if (next != last) {
                                last = next
                                progress(next)
                            }
                        }
                    }
                }
            }
            if (total <= 0) {
                progress(100)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun verifySha256(file: File, expected: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) {
                    break
                }
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        check(actual.equals(expected, ignoreCase = true)) { "download is damaged (SHA-256 mismatch); try again" }
    }

    companion object {
        /** Creates a runtime tied to the application's process lifetime. */
        fun create(context: Context, config: AslConfig): AslRuntime {
            return AslRuntime(context.applicationContext, config)
        }
    }
}

/** Internal runtime mechanics, kept visible for the colocated JVM safety tests. */
object AslRuntimeFiles {
    val FAKE_PROC = linkedMapOf(
        "loadavg" to "0.12 0.07 0.02 2/165 765\n",
        "stat" to (
            "cpu  1957 0 2877 93280 262 342 254 87 0 0\n" +
                "cpu0 31 0 226 12027 82 10 4 9 0 0\n" +
                "intr 63361 0 9 0 0 0 0 0 0 1 0 0 0 0 0 0\n" +
                "ctxt 38014093\nbtime 1694292441\nprocesses 26442\n" +
                "procs_running 1\nprocs_blocked 0\n" +
                "softirq 75663 0 5903 6 25375 10774 0 243 11685 0 21677\n"
            ),
        "uptime" to "0.00 0.00\n", "version" to "Linux version (unavailable on Android)\n",
        "vmstat" to (
            "nr_free_pages 1743136\nnr_zone_inactive_anon 179281\n" +
                "nr_zone_active_anon 7183\nnr_zone_inactive_file 22858\n" +
                "nr_zone_active_file 51328\nnr_mlock 0\npgpgin 198919\npgpgout 0\n"
            ),
        "sys/kernel/cap_last_cap" to "40\n", "sys/fs/inotify/max_user_watches" to "4096\n",
    )
    /** Resolves the configured rootfs beneath [filesDir]. */
    fun rootfs(filesDir: File, config: AslConfig): File = File(filesDir, config.rootfsDirName)

    /** Checks the configured marker, login program, and required install paths. */
    fun installed(filesDir: File, config: AslConfig): Boolean {
        val root = rootfs(filesDir, config)
        return File(root, config.installMarkerName).isFile &&
            File(root, config.loginProgram.removePrefix("/")).exists() &&
            config.installCheckPaths.all { File(root, it.removePrefix("/")).exists() }
    }

    /** Builds the host command that starts a program under the configured rootfs. */
    fun command(
        filesDir: File,
        nativeLibDir: File,
        cacheDir: File,
        config: AslConfig,
        cwd: String?,
        readable: (String) -> Boolean = { File(it).canRead() },
        exists: (String) -> Boolean = { File(it).exists() },
        program: List<String> = listOf(config.loginProgram),
    ): AslCommand {
        val root = rootfs(filesDir, config)
        val args = mutableListOf(
            "--kill-on-exit", "--link2symlink", "--sysvipc", "-L", "-0",
            "--rootfs=${root.path}", "--cwd=/root", "--bind=/dev", "--bind=/proc",
            "--bind=/sys", "--bind=/dev/urandom:/dev/random",
            "--bind=/proc/self/fd:/dev/fd", "--bind=/proc/self/fd/0:/dev/stdin",
            "--bind=/proc/self/fd/1:/dev/stdout", "--bind=/proc/self/fd/2:/dev/stderr",
            "--bind=${root.path}/tmp:/dev/shm",
        )
        for ((name, _) in FAKE_PROC) {
            if (!readable("/proc/$name")) {
                args += "--bind=${root.path}/${config.runtimeStateDir}/proc/$name:/proc/$name"
            }
        }
        if (exists("/storage")) {
            args += "--bind=/storage"
        }
        if (exists("/storage/emulated/0")) {
            args += "--bind=/storage/emulated/0:/sdcard"
        }
        val oldHome = File(filesDir, "home")
        if (exists(oldHome.path)) {
            args += "--bind=${oldHome.path}:/root/old-home"
        }
        val guestCwd = cwd?.takeIf { it.startsWith("/") && !it.contains('\n') }
        args += listOf(
            "/usr/bin/env", "-i", "HOME=/root", "USER=root", "LOGNAME=root",
            "TERM=xterm-256color", "COLORTERM=truecolor", "LANG=en_US.UTF-8", "TMPDIR=/tmp",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/bin:/usr/sbin:/bin:/sbin",
        )
        if (guestCwd != null) {
            args += "TL_CWD=$guestCwd"
        }
        args += program
        return AslCommand(
            executable = File(nativeLibDir, "libproot.so").path,
            arguments = args,
            environment = mapOf(
                "LD_LIBRARY_PATH" to nativeLibDir.path,
                "PROOT_LOADER" to File(nativeLibDir, "libproot-loader.so").path,
                "PROOT_TMP_DIR" to File(cacheDir, "proot").path,
                "TERM" to "xterm-256color",
                "HOME" to root.path,
                "PATH" to "/system/bin",
            ),
            workingDirectory = root.path,
        )
    }

    /** Renders a resolver configuration with safe fallback servers. */
    fun resolvConf(dns: List<String>): String {
        val servers = dns.filter { it.matches(Regex("[0-9a-fA-F.:]+")) }.distinct()
        val all = if (servers.isEmpty()) {
            listOf("1.1.1.1", "8.8.8.8")
        } else {
            (servers.take(2) + listOf("1.1.1.1", "8.8.8.8").filter { it !in servers }).take(3)
        }
        return all.joinToString("") { "nameserver $it\n" } + "options timeout:2 attempts:2\n"
    }

    /** Writes resolver configuration when the configured rootfs exists. */
    fun writeDns(filesDir: File, dns: List<String>, config: AslConfig) {
        val root = rootfs(filesDir, config)
        if (root.isDirectory) {
            writeIfChanged(File(root, "etc/resolv.conf"), resolvConf(dns).toByteArray(), false)
        }
    }

    /** Updates mutable runtime state and overlay files in the configured rootfs. */
    fun prepare(
        filesDir: File,
        cacheDir: File,
        dns: List<String>,
        overlay: Map<String, ByteArray>,
        config: AslConfig,
        device: String = "",
        uptimeSeconds: Long = 0,
    ) {
        val root = rootfs(filesDir, config)
        if (!root.isDirectory) {
            return
        }
        File(cacheDir, "proot").mkdirs()
        File(root, "tmp").mkdirs()
        writeDns(filesDir, dns, config)
        writeIfChanged(
            File(root, "etc/hosts"),
            (
                "127.0.0.1 localhost.localdomain localhost\n" +
                    "::1 localhost.localdomain localhost ip6-localhost ip6-loopback\n"
                ).toByteArray(),
            false,
        )
        for ((name, content) in FAKE_PROC) {
            val text = if (name == "uptime") "$uptimeSeconds.00 0.00\n" else content
            writeIfChanged(
                File(root, "${config.runtimeStateDir}/proc/$name"),
                text.toByteArray(),
                false,
            )
        }
        writeIfChanged(
            File(root, "${config.runtimeStateDir}/device"),
            "${device.replace('\n', ' ').trim()}\n".toByteArray(),
            false,
        )
        for ((path, bytes) in overlay) {
            require(!path.startsWith("/") && !path.split('/').contains("..")) {
                "bad overlay path $path"
            }
            val executable = path.startsWith("usr/local/bin/") ||
                path.startsWith("usr/local/libexec/")
            writeIfChanged(File(root, path), bytes, executable)
        }
    }

    /** Deletes [file] without following symbolic links. */
    fun deleteTree(file: File) {
        val path = file.toPath()
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
            return
        }
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            file.setWritable(true, true)
            file.setExecutable(true, true)
            file.setReadable(true, true)
            file.listFiles()?.forEach(::deleteTree)
        }
        Files.deleteIfExists(path)
    }

    private fun writeIfChanged(file: File, bytes: ByteArray, executable: Boolean) {
        if (Files.isSymbolicLink(file.toPath())) {
            file.delete()
        }
        if (!(file.isFile && file.readBytes().contentEquals(bytes))) {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
        file.setReadable(true, false)
        if (executable) {
            file.setExecutable(true, false)
        }
    }
}
