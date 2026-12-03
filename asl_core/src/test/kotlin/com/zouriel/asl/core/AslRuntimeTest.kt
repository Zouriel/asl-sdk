package com.zouriel.asl.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AslRuntimeTest {
    private lateinit var dir: File
    private lateinit var files: File
    private lateinit var native: File
    private lateinit var cache: File
    private val config = AslConfig(
        hostPackageName = "test.host",
        rootfsDirName = "test-rootfs",
        installMarkerName = ".installed",
        loginProgram = "/usr/local/libexec/login",
        installCheckPaths = listOf("usr/bin/test-shell"),
        execProgram = "/usr/local/libexec/exec",
        runtimeStateDir = "var/runtime",
        packageRepoUrl = null,
        keepAlivePrefsName = "test_keepalive",
        notification = KeepAliveNotificationConfig(
            channelId = "test",
            channelName = "Test",
            channelDescription = "Test notification",
            notificationId = 1,
            title = { "" },
            text = { "" },
            wakeActionLabel = { "" },
            specialUseSubtype = "test",
            smallIconResId = 0,
            launchIntent = { android.content.Intent() },
        ),
    )

    @Before fun setUp() {
        dir = Files.createTempDirectory("arch-userland").toFile()
        files = File(dir, "files").apply { mkdirs() }
        native = File(dir, "lib").apply { mkdirs() }
        cache = File(dir, "cache").apply { mkdirs() }
    }

    @After fun tearDown() {
        AslRuntimeFiles.deleteTree(dir)
    }

    private fun command(
        cwd: String? = null,
        unreadable: Set<String> = emptySet(),
        missing: Set<String> = emptySet(),
    ) = AslRuntimeFiles.command(
        filesDir = files,
        nativeLibDir = native,
        cacheDir = cache,
        config = config,
        cwd = cwd,
        readable = { it !in unreadable },
        exists = { it !in missing },
    )

    @Test fun startsProotFromTheAppsLibraryFolder() {
        val c = command()
        assertEquals(File(native, "libproot.so").path, c.executable)
        assertEquals(native.path, c.environment["LD_LIBRARY_PATH"])
        assertEquals(File(native, "libproot-loader.so").path, c.environment["PROOT_LOADER"])
        assertEquals(File(cache, "proot").path, c.environment["PROOT_TMP_DIR"])
        assertTrue(c.arguments.contains("--rootfs=${File(files, "test-rootfs").path}"))
        assertTrue(c.arguments.contains("-0"))
        assertTrue(c.arguments.contains("--link2symlink"))
        // A clean environment inside, then the login script.
        val env = c.arguments.indexOf("/usr/bin/env")
        assertEquals("-i", c.arguments[env + 1])
        assertEquals("/usr/local/libexec/login", c.arguments.last())
        assertTrue(c.arguments.contains("HOME=/root"))
    }

    @Test fun phoneStorageAndAndroidPathsAreBoundWhenPresent() {
        val c = command()
        assertTrue(c.arguments.contains("--bind=/storage/emulated/0:/sdcard"))
        val none = command(missing = setOf("/storage", "/storage/emulated/0"))
        assertFalse(none.arguments.any { it.startsWith("--bind=/storage") })
        // The real kernel shows (no made-up release), and Android's /system
        // isn't mounted: its programs can't run under proot anyway.
        assertFalse(c.arguments.any { it.startsWith("--kernel-release") || it == "--bind=/system" })
    }

    @Test fun theOldTerminalsHomeShowsUpAsOldHome() {
        val old = File(files, "home").path
        assertTrue(command().arguments.contains("--bind=$old:/root/old-home"))
        assertFalse(command(missing = setOf(old)).arguments.any { it.endsWith(":/root/old-home") })
    }

    @Test fun hiddenProcFilesGetStandIns() {
        val c = command(unreadable = setOf("/proc/stat", "/proc/loadavg"))
        val root = File(files, "test-rootfs").path
        assertTrue(c.arguments.contains("--bind=$root/var/runtime/proc/stat:/proc/stat"))
        assertTrue(c.arguments.contains("--bind=$root/var/runtime/proc/loadavg:/proc/loadavg"))
        assertFalse(c.arguments.any { it.endsWith(":/proc/uptime") })
    }

    @Test fun aRestoredFolderIsPassedOnlyWhenSane() {
        assertTrue(command("/root/project").arguments.contains("TL_CWD=/root/project"))
        assertFalse(command("relative").arguments.any { it.startsWith("TL_CWD=") })
        assertFalse(command("/root/a\nPATH=/evil").arguments.any { it.startsWith("TL_CWD=") })
        assertFalse(command(null).arguments.any { it.startsWith("TL_CWD=") })
    }

    @Test fun prepareWritesDnsProcAndOverlayAndRefusesEscapes() {
        val root = File(files, "test-rootfs").apply { mkdirs() }
        AslRuntimeFiles.prepare(
            files,
            cache,
            listOf("192.168.1.1", "bad;value", "2001:db8::1"),
            mapOf(
                "usr/local/bin/phone" to "#!/bin/bash\n".toByteArray(),
                "etc/fish/conf.d/x.fish" to "set x\n".toByteArray(),
            ),
            config,
        )
        assertEquals("nameserver 192.168.1.1\nnameserver 2001:db8::1\nnameserver 1.1.1.1\noptions timeout:2 attempts:2\n", File(root, "etc/resolv.conf").readText())
        assertTrue(File(root, "usr/local/bin/phone").canExecute())
        assertFalse(File(root, "etc/fish/conf.d/x.fish").canExecute())
        assertTrue(File(root, "var/runtime/proc/stat").readText().startsWith("cpu "))
        AslRuntimeFiles.prepare(
            files, cache, emptyList(), emptyMap(), config,
            device = "Android 17 (SM-S938B)\n", uptimeSeconds = 93784,
        )
        assertEquals("Android 17 (SM-S938B)\n", File(root, "var/runtime/device").readText())
        assertEquals("93784.00 0.00\n", File(root, "var/runtime/proc/uptime").readText())
        AslRuntimeFiles.prepare(files, cache, emptyList(), emptyMap(), config)
        assertEquals("nameserver 1.1.1.1\nnameserver 8.8.8.8\noptions timeout:2 attempts:2\n", File(root, "etc/resolv.conf").readText())
        try {
            AslRuntimeFiles.prepare(
                files, cache, emptyList(), mapOf("../outside" to ByteArray(1)), config,
            )
            throw AssertionError("escape accepted")
        } catch (_: IllegalArgumentException) { }
        assertFalse(File(files, "outside").exists())
    }

    @Test fun resolvConfKeepsTheNetworksServersFirstWithAShortTimeout() {
        assertEquals(
            "nameserver 100.100.100.100\nnameserver 1.1.1.1\nnameserver 8.8.8.8\noptions timeout:2 attempts:2\n",
            AslRuntimeFiles.resolvConf(listOf("100.100.100.100", "100.100.100.100")),
        )
        // glibc reads three servers: the network's first two, then a public one.
        assertEquals(
            "nameserver 10.0.0.1\nnameserver 10.0.0.2\nnameserver 1.1.1.1\noptions timeout:2 attempts:2\n",
            AslRuntimeFiles.resolvConf(listOf("10.0.0.1", "10.0.0.2", "10.0.0.3")),
        )
    }

    @Test fun aSymlinkedResolvConfIsReplacedNotFollowed() {
        val root = File(files, "test-rootfs").apply { mkdirs() }
        val outside = File(dir, "host-resolv.conf").apply { writeText("keep me\n") }
        File(root, "etc").mkdirs()
        Files.createSymbolicLink(File(root, "etc/resolv.conf").toPath(), outside.toPath())
        AslRuntimeFiles.prepare(files, cache, listOf("9.9.9.9"), emptyMap(), config)
        assertEquals("keep me\n", outside.readText())
        assertFalse(Files.isSymbolicLink(File(root, "etc/resolv.conf").toPath()))
        assertEquals("nameserver 9.9.9.9\nnameserver 1.1.1.1\nnameserver 8.8.8.8\noptions timeout:2 attempts:2\n", File(root, "etc/resolv.conf").readText())
    }

    @Test fun deleteTreeNeverFollowsLinksOutAndClearsReadOnlyFolders() {
        val phone = File(dir, "phone-storage").apply { mkdirs() }
        val precious = File(phone, "photo.jpg").apply { writeText("x") }
        val root = File(dir, "test-rootfs").apply { mkdirs() }
        Files.createSymbolicLink(File(root, "sdcard-link").toPath(), phone.toPath())
        Files.createSymbolicLink(File(root, "dangling").toPath(), File(dir, "nothing-here").toPath())
        val locked = File(root, "usr/share/locked").apply { mkdirs() }
        File(locked, "f").writeText("y")
        locked.setWritable(false, false)
        AslRuntimeFiles.deleteTree(root)
        assertFalse(root.exists())
        assertTrue(precious.isFile)
    }

    @Test fun installedNeedsTheMarkerAndTheShell() {
        val root = File(files, "test-rootfs")
        File(root, "usr/bin").mkdirs()
        File(root, "usr/local/libexec").mkdirs()
        File(root, "usr/bin/test-shell").writeText("")
        File(root, "usr/local/libexec/login").writeText("")
        assertFalse(AslRuntimeFiles.installed(files, config))
        File(root, config.installMarkerName).writeText("ok\n")
        assertTrue(AslRuntimeFiles.installed(files, config))
    }

    /** A supplied rootfs archive unpacks with links and modes intact. */
    @Test fun unpacksTheSuppliedRootfsImage() {
        val archive = System.getenv("ASL_ROOTFS_ARCHIVE")?.let(::File)
        Assume.assumeTrue("ASL_ROOTFS_ARCHIVE not set", archive?.isFile == true)
        val staging = File(dir, "staging")
        RootfsExtractor().extract(archive!!, staging)
        assertTrue(File(staging, "usr/bin/env").canExecute())
        assertTrue(File(staging, "usr/bin/sh").exists())
        // /bin -> usr/bin and similar links survive as links.
        assertTrue(Files.isSymbolicLink(File(staging, "bin").toPath()))
        assertEquals("usr/bin", Files.readSymbolicLink(File(staging, "bin").toPath()).toString())
        assertTrue(File(staging, "usr/share").canWrite())
    }
}
