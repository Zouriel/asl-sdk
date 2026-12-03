package com.zouriel.asl.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream

/** Extracts an Arch rootfs tar.xz into app-private storage without following archive links. */
/** Safely extracts a rootfs archive. Public so hosts can test their own images. */
class RootfsExtractor {
    /** Unpacks [archive] into [staging], which must be absent or empty. */
    fun extract(archive: File, staging: File, onProgress: (Double) -> Unit = {}) {
        val stagingPath = staging.toPath().toAbsolutePath().normalize()
        prepareStaging(stagingPath)
        val directories = linkedMapOf<Path, Int>()
        val extractedFiles = mutableMapOf<String, Path>()
        val progress = ProgressReporter(archive.length(), onProgress)

        CountingInputStream(BufferedInputStream(FileInputStream(archive)), progress).use { counted ->
            XZCompressorInputStream(counted).use { xz ->
                TarArchiveInputStream(BufferedInputStream(xz)).use { tar ->
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        val relative = archiveName(entry.name)
                        if (relative == null) continue
                        val destination = safePath(stagingPath, relative)

                        when {
                            entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO -> {
                                // Device nodes and FIFOs cannot be created by an Android app.
                            }
                            entry.isDirectory -> {
                                checkParentComponents(stagingPath, destination)
                                ensureParents(stagingPath, destination.parent, directories)
                                createDirectory(destination)
                                directories[destination] = entry.mode and 0x1ff
                            }
                            entry.isSymbolicLink -> {
                                checkParentComponents(stagingPath, destination)
                                ensureParents(stagingPath, destination.parent, directories)
                                if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                                    throw IOException("archive entry already exists: ${entry.name}")
                                }
                                Files.createSymbolicLink(destination, Path.of(entry.linkName))
                            }
                            entry.isLink -> {
                                checkParentComponents(stagingPath, destination)
                                ensureParents(stagingPath, destination.parent, directories)
                                if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                                    throw IOException("archive entry already exists: ${entry.name}")
                                }
                                val targetName = archiveName(entry.linkName)
                                    ?: throw IOException("invalid hard-link target: ${entry.linkName}")
                                val target = extractedFiles[targetName]
                                    ?: throw IOException("hard-link target was not extracted: ${entry.linkName}")
                                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                                    throw IOException("hard-link target is not a regular file: ${entry.linkName}")
                                }
                                copyFile(target, destination)
                                setMode(destination, entry.mode and 0x1ff, regular = true)
                                extractedFiles[relative] = destination
                            }
                            entry.isFile -> {
                                checkParentComponents(stagingPath, destination)
                                ensureParents(stagingPath, destination.parent, directories)
                                if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                                    throw IOException("archive entry already exists: ${entry.name}")
                                }
                                writeFile(tar, destination)
                                setMode(destination, entry.mode and 0x1ff, regular = true)
                                extractedFiles[relative] = destination
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }

        for ((directory, mode) in directories) {
            setMode(directory, mode, regular = false)
        }
        progress.finish()
    }

    private fun prepareStaging(root: Path) {
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("staging is not a directory: $root")
            }
            Files.newDirectoryStream(root).use { if (it.iterator().hasNext()) throw IOException("staging is not empty: $root") }
        } else {
            Files.createDirectories(root)
        }
    }

    private fun archiveName(raw: String): String? {
        var name = raw.replace('\\', '/')
        while (name.startsWith("./")) name = name.substring(2)
        if (name == "." || name.isEmpty()) return null
        if (name.startsWith('/') || name.split('/').any { it == ".." }) {
            throw IOException("archive entry escapes staging: $raw")
        }
        return name
    }

    private fun safePath(root: Path, relative: String): Path {
        val path = root.resolve(relative).normalize()
        if (!path.startsWith(root) || path == root) throw IOException("archive entry escapes staging: $relative")
        return path
    }

    private fun checkParentComponents(root: Path, destination: Path) {
        var current = destination.parent
        while (current != null && current != root) {
            if (Files.isSymbolicLink(current)) throw IOException("symlinked parent in archive path: $destination")
            current = current.parent
        }
        if (current != root) throw IOException("archive path is outside staging: $destination")
    }

    private fun createDirectory(path: Path) {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("not a directory: $path")
        } else {
            Files.createDirectory(path)
        }
    }

    private fun ensureParents(root: Path, parent: Path?, directories: MutableMap<Path, Int>) {
        if (parent == null) throw IOException("archive entry has no parent")
        val relative = root.relativize(parent)
        var current = root
        for (component in relative) {
            current = current.resolve(component.toString())
            if (Files.isSymbolicLink(current)) throw IOException("symlinked parent in archive path: $current")
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) throw IOException("not a directory: $current")
            } else {
                Files.createDirectory(current)
                directories.putIfAbsent(current, 0x1c0)
            }
        }
    }

    private fun writeFile(input: InputStream, path: Path) {
        BufferedOutputStream(FileOutputStream(path.toFile())).use { output -> input.copyTo(output) }
    }

    private fun copyFile(source: Path, destination: Path) {
        Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS).use { input -> writeFile(input, destination) }
    }

    private fun setMode(path: Path, mode: Int, regular: Boolean) {
        val effective = (mode and 0x1ff) or if (regular) 0x180 else 0x1c0
        val permissions = buildSet {
            if ((effective and 0x100) != 0) add(PosixFilePermission.OWNER_READ)
            if ((effective and 0x80) != 0) add(PosixFilePermission.OWNER_WRITE)
            if ((effective and 0x40) != 0) add(PosixFilePermission.OWNER_EXECUTE)
            if ((effective and 0x20) != 0) add(PosixFilePermission.GROUP_READ)
            if ((effective and 0x10) != 0) add(PosixFilePermission.GROUP_WRITE)
            if ((effective and 0x8) != 0) add(PosixFilePermission.GROUP_EXECUTE)
            if ((effective and 0x4) != 0) add(PosixFilePermission.OTHERS_READ)
            if ((effective and 0x2) != 0) add(PosixFilePermission.OTHERS_WRITE)
            if ((effective and 0x1) != 0) add(PosixFilePermission.OTHERS_EXECUTE)
        }
        Files.setPosixFilePermissions(path, permissions)
    }

    private class CountingInputStream(input: InputStream, private val progress: ProgressReporter) : FilterInputStream(input) {
        override fun read(): Int = super.read().also { if (it >= 0) progress.bytesRead(1) }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = super.read(buffer, offset, length).also {
            if (it > 0) progress.bytesRead(it.toLong())
        }
    }

    private class ProgressReporter(private val total: Long, private val callback: (Double) -> Unit) {
        private var read = 0L
        private var bucket = -1
        fun bytesRead(count: Long) {
            read += count
            if (total <= 0) return
            val next = ((read.coerceAtMost(total) * 100) / total).toInt()
            if (next > bucket) {
                bucket = next
                callback(next / 100.0)
            }
        }
        fun finish() { callback(1.0) }
    }
}
