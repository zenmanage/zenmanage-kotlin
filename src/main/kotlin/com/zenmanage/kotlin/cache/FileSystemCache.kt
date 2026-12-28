package com.zenmanage.kotlin.cache

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFileAttributeView
import java.util.Base64
import java.util.UUID

// Sticks to the java.nio.file calls Android has from API 26. Path.of, Files.readString and
// Files.writeString only arrived much later.
public class FileSystemCache internal constructor(private val cacheDirectory: Path, private val now: () -> Long) : Cache {
    public constructor(cacheDirectory: Path) : this(cacheDirectory, System::currentTimeMillis)

    public constructor(cacheDirectory: String) : this(Paths.get(cacheDirectory))

    init {
        bestEffort { Files.createDirectories(cacheDirectory) }
    }

    /**
     * A file that has expired or can't be read stays until the next [set] replaces it. Another process may have just
     * done that, and deleting it here would cost the new value.
     */
    override fun get(key: String): String? {
        val filePath = cacheFilePath(key)
        if (!Files.exists(filePath)) {
            return null
        }

        val content = bestEffort { String(Files.readAllBytes(filePath), StandardCharsets.UTF_8) } ?: return null
        val separator = content.indexOf('\n')
        val expiresAt = if (separator < 0) null else content.substring(0, separator).toLongOrNull()
        return if (expiresAt == null || expiresAt < now()) null else content.substring(separator + 1)
    }

    /**
     * Saves a value. It is written to a file next to the old one, which then takes its place, so a process that reads at
     * the same moment gets the old value or the new one, never half of it.
     */
    override fun set(key: String, value: String, ttlSeconds: Long): Unit {
        val filePath = cacheFilePath(key)
        val content = "${expiresAt(now(), ttlSeconds)}\n$value".toByteArray(StandardCharsets.UTF_8)
        bestEffort { replace(filePath, content, key) }
    }

    private fun replace(filePath: Path, content: ByteArray, key: String) {
        val newPath = cacheDirectory.resolve("${encoded(key)}.${UUID.randomUUID()}$UNFINISHED_EXTENSION")

        try {
            copyAccess(filePath, newPath)
            Files.write(newPath, content)
            Files.move(newPath, filePath, StandardCopyOption.ATOMIC_MOVE)
        } catch (exception: IOException) {
            bestEffort { Files.deleteIfExists(newPath) }
            // Windows may not replace a file that another process has open, and a directory can be read-only while the
            // file is not. Any other failure, such as a full disk, doesn't cost the old value. Nor does an interrupted
            // thread, which could only empty the file.
            val isReplacingDenied = exception is AccessDeniedException || exception is AtomicMoveNotSupportedException
            if (isReplacingDenied && !Thread.currentThread().isInterrupted) {
                bestEffort { Files.write(filePath, content) }
            }
        }
    }

    override fun has(key: String): Boolean = get(key) != null

    override fun delete(key: String): Unit {
        bestEffort { Files.deleteIfExists(cacheFilePath(key)) }
    }

    override fun clear(): Unit {
        bestEffort {
            Files.list(cacheDirectory).use { paths ->
                paths
                    .filter { path -> path.fileName.toString().let { it.endsWith(EXTENSION) || it.endsWith(UNFINISHED_EXTENSION) } }
                    .forEach { Files.deleteIfExists(it) }
            }
        }
    }

    /**
     * Makes an empty file that the same users can read and write as the old one, as far as this process may do that. Two
     * processes that share a cache can run as different users.
     */
    private fun copyAccess(oldPath: Path, newPath: Path) {
        val oldFile = Files.getFileAttributeView(oldPath, PosixFileAttributeView::class.java)
        if (oldFile == null || !Files.exists(oldPath)) {
            return
        }

        Files.createFile(newPath)
        val newFile = Files.getFileAttributeView(newPath, PosixFileAttributeView::class.java)
        try {
            val access = oldFile.readAttributes()
            newFile.setPermissions(access.permissions())
            newFile.setGroup(access.group())
            newFile.owner = access.owner()
        } catch (_: IOException) {
            // Only root can give a file away, and not every file system has permissions.
        }
    }

    private fun cacheFilePath(key: String): Path = cacheDirectory.resolve(encoded(key) + EXTENSION)

    private fun encoded(key: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray(StandardCharsets.UTF_8))

    /** The result, or null if it failed. The SDK works without its cache. */
    private inline fun <T> bestEffort(action: () -> T): T? =
        try {
            action()
        } catch (_: Exception) {
            null
        }

    private companion object {
        private const val EXTENSION: String = ".json"
        private const val UNFINISHED_EXTENSION: String = "$EXTENSION.tmp"
    }
}
