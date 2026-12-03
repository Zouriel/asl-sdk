package com.zouriel.asl.core

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootfsExtractorTest {
    @Test
    fun extractsDirectoriesFilesAndExecutable() = fixture { archive, staging ->
        tar(
            archive,
            file("usr/bin/app", "#!/bin/sh\n", 493),
            file("usr/share/readme", "hello", 420),
        )
        extract(archive, staging)
        assertEquals("hello", File(staging, "usr/share/readme").readText())
        assertTrue(Files.getPosixFilePermissions(File(staging, "usr/bin/app").toPath()).contains(PosixFilePermission.OWNER_EXECUTE))
    }

    @Test
    fun delayedDirectoryModeAllowsChildrenAndKeepsOwnerWritable() = fixture { archive, staging ->
        tar(archive, directory("readonly", 365), file("readonly/child", "x", 292))
        extract(archive, staging)
        val permissions = Files.getPosixFilePermissions(File(staging, "readonly").toPath())
        assertTrue(File(staging, "readonly/child").isFile)
        assertTrue(permissions.contains(PosixFilePermission.OWNER_WRITE))
        assertTrue(permissions.contains(PosixFilePermission.OTHERS_READ))
        assertTrue(permissions.contains(PosixFilePermission.OWNER_EXECUTE))
    }

    @Test
    fun preservesAbsoluteAndRelativeSymlinkTargets() = fixture { archive, staging ->
        tar(archive, symlink("absolute", "/usr/lib/libx.so.1"), symlink("relative", "usr/bin/app"))
        extract(archive, staging)
        assertEquals("/usr/lib/libx.so.1", Files.readSymbolicLink(File(staging, "absolute").toPath()).toString())
        assertEquals("usr/bin/app", Files.readSymbolicLink(File(staging, "relative").toPath()).toString())
    }

    @Test
    fun hardLinkIsAnIndependentCopy() = fixture { archive, staging ->
        tar(archive, file("source", "before", 420), hardLink("copy", "source"))
        extract(archive, staging)
        val source = File(staging, "source")
        val copy = File(staging, "copy")
        assertEquals("before", copy.readText())
        source.writeText("after")
        assertEquals("before", copy.readText())
    }

    @Test
    fun rejectsEscapingEntryWithoutWritingOutsideStaging() = fixture { archive, staging ->
        tar(archive, file("../evil", "bad", 420))
        assertThrowsIOException { extract(archive, staging) }
        assertFalse(File(staging.parentFile, "evil").exists())
    }

    @Test
    fun rejectsWritingThroughSymlinkedParent() = fixture { archive, staging ->
        val outside = File(staging.parentFile, "outside").apply { mkdirs() }
        tar(archive, symlink("out", outside.path), file("out/pwned", "bad", 420))
        assertThrowsIOException { extract(archive, staging) }
        assertFalse(File(outside, "pwned").exists())
    }

    @Test
    fun skipsCharacterDevices() = fixture { archive, staging ->
        tar(archive, special("dev/console", TarConstants.LF_CHR))
        extract(archive, staging)
        assertFalse(File(staging, "dev/console").exists())
    }

    @Test
    fun reportsMonotonicProgressThroughOne() = fixture { archive, staging ->
        tar(archive, file("data", "x".repeat(100_000), 420))
        val progress = mutableListOf<Double>()
        extract(archive, staging) { progress += it }
        assertTrue(progress.isNotEmpty())
        assertEquals(1.0, progress.last(), 0.0)
        assertTrue(progress.zipWithNext().all { it.first <= it.second })
        assertTrue(progress.size <= 101)
    }

    @Test
    fun extractsPaxLongName() = fixture { archive, staging ->
        val name = "long/" + "n".repeat(130)
        tar(archive, file(name, "long contents", 420))
        extract(archive, staging)
        assertEquals("long contents", File(staging, name).readText())
    }

    private fun extract(archive: File, staging: File, onProgress: (Double) -> Unit = {}) =
        RootfsExtractor().extract(archive, staging, onProgress)

    private fun assertThrowsIOException(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected IOException")
        } catch (_: java.io.IOException) {
            // expected
        }
    }

    private data class Spec(val entry: TarArchiveEntry, val content: ByteArray = byteArrayOf())

    private fun file(name: String, content: String, mode: Int = 420): Spec {
        val bytes = content.toByteArray()
        return Spec(TarArchiveEntry(name).apply { setMode(mode); size = bytes.size.toLong() }, bytes)
    }

    private fun directory(name: String, mode: Int) =
        Spec(TarArchiveEntry(name, TarConstants.LF_DIR).apply { setMode(mode) })

    private fun symlink(name: String, target: String) =
        Spec(TarArchiveEntry(name, TarConstants.LF_SYMLINK).apply { linkName = target })

    private fun hardLink(name: String, target: String) =
        Spec(TarArchiveEntry(name, TarConstants.LF_LINK).apply { linkName = target })

    private fun special(name: String, type: Byte) = Spec(TarArchiveEntry(name, type))

    private fun tar(file: File, vararg specs: Spec) {
        XZCompressorOutputStream(file.outputStream()).use { compressed ->
            TarArchiveOutputStream(compressed).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for (spec in specs) {
                    tar.putArchiveEntry(spec.entry)
                    tar.write(spec.content)
                    tar.closeArchiveEntry()
                }
                tar.finish()
            }
        }
    }

    private fun fixture(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("rootfs-extractor-test").toFile()
        try {
            block(File(root, "rootfs.tar.xz"), File(root, "staging"))
        } finally {
            root.deleteRecursively()
        }
    }
}
