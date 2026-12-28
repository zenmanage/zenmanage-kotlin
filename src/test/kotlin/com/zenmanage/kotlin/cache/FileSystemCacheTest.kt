package com.zenmanage.kotlin.cache

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class FileSystemCacheTest {
    @Test
    fun persistsAndLoadsValues() {
        val directory = Files.createTempDirectory("zenmanage-fs-cache")
        val cache = FileSystemCache(directory)

        cache.set("rules", "{\"v\":1}", 60)
        assertThat(cache.get("rules")).isEqualTo("{\"v\":1}")
    }

    @Test
    fun clearRemovesPersistedFiles() {
        val directory = Files.createTempDirectory("zenmanage-fs-cache-clear")
        val cache = FileSystemCache(directory)

        cache.set("a", "x", 60)
        cache.set("b", "y", 60)
        cache.clear()

        assertThat(cache.has("a")).isFalse()
        assertThat(cache.has("b")).isFalse()
    }

    @Test
    fun aDirectoryGivenAsAStringIsCreatedAndSharedBetweenInstances() {
        val directory = Files.createTempDirectory("zenmanage-fs-cache-string").resolve("nested")

        FileSystemCache(directory.toString()).set("rules", "line one\nline two é", 60)

        assertThat(FileSystemCache(directory.toString()).get("rules")).isEqualTo("line one\nline two é")
    }

    @Test
    fun readingAnOldOrUnreadableFileDoesNotDeleteIt(@TempDir directory: Path) {
        // Another process may have replaced it since it was read.
        val cache = FileSystemCache(directory)
        val file = directory.resolve(FILE_NAME)
        for (content in listOf("", "half a fi", "x\nvalue", "1\nexpired")) {
            Files.write(file, content.toByteArray())
            assertThat(cache.get("key")).isNull()
            assertThat(file).exists()
        }

        cache.set("key", "value", 60)
        assertThat(cache.get("key")).isEqualTo("value")
    }

    @Test
    fun aReaderNeverSeesHalfAValue(@TempDir directory: Path) {
        // Large enough to be written in several steps.
        val values = listOf("a".repeat(3_000_000), "b".repeat(2_000_000))
        val writer = FileSystemCache(directory)
        writer.set("key", values[0], 60)
        val stop = AtomicBoolean()
        val writing = thread {
            var round = 0
            while (!stop.get()) {
                writer.set("key", values[++round % 2], 60)
            }
        }

        try {
            val reader = FileSystemCache(directory)
            repeat(300) {
                assertThat(reader.get("key") in values).isTrue()
            }
        } finally {
            stop.set(true)
            writing.join()
        }
    }

    @Test
    fun setLeavesOneFileAndClearRemovesUnfinishedOnes(@TempDir directory: Path) {
        val cache = FileSystemCache(directory)
        cache.set("key", "one", 60)
        cache.set("key", "two", 60)
        assertThat(directory.toFile().list()).containsExactly(FILE_NAME)
        assertThat(cache.get("key")).isEqualTo("two")

        Files.write(directory.resolve("a2V5.0b5c.json.tmp"), "left by a process that was killed".toByteArray())
        Files.write(directory.resolve("notes.txt"), "not ours".toByteArray())
        cache.clear()
        assertThat(directory.toFile().list()).containsExactly("notes.txt")
    }

    @Test
    fun aNewValueKeepsTheAccessOfTheOldFile(@TempDir directory: Path) {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val cache = FileSystemCache(directory)
        val plain = Files.write(directory.resolve("plain"), "x".toByteArray())
        cache.set("key", "one", 60)
        val file = directory.resolve(FILE_NAME)
        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(Files.getPosixFilePermissions(plain))

        val access = PosixFilePermissions.fromString("rw-------")
        Files.setPosixFilePermissions(file, access)
        cache.set("key", "two", 60)
        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(access)
        assertThat(cache.get("key")).isEqualTo("two")
    }

    @Test
    fun aFileInAReadOnlyDirectoryIsStillWrittenButNotByAnInterruptedThread(@TempDir directory: Path) {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val cache = FileSystemCache(directory)
        cache.set("key", "one", 60)
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"))
        try {
            cache.set("key", "two", 60)
            assertThat(cache.get("key")).isEqualTo("two")

            // The write would end after it had emptied the file.
            Thread.currentThread().interrupt()
            cache.set("key", "three", 60)
            assertThat(Thread.interrupted()).isTrue()
            assertThat(cache.get("key")).isEqualTo("two")
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun aLifetimeThatIsTooLongForTheClockIsForever(@TempDir directory: Path) {
        for (cache in listOf(FileSystemCache(directory), InMemoryCache(), SharedPreferencesCache(FakeSharedPreferences()))) {
            cache.set("key", "value", Long.MAX_VALUE)
            assertThat(cache.has("key")).isTrue()
        }
        for (cache in listOf(FileSystemCache(directory), InMemoryCache())) {
            cache.set("key", "value", Long.MIN_VALUE)
            assertThat(cache.has("key")).isFalse()
        }
    }

    private companion object {
        const val FILE_NAME = "a2V5.json"
    }
}
