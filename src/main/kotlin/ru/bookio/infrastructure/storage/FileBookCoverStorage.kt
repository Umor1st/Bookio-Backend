package ru.bookio.infrastructure.storage

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import org.slf4j.LoggerFactory
import ru.bookio.application.books.BookCoverStorage

internal class FileBookCoverStorage(path: Path) : BookCoverStorage {
    private val root = Files.createDirectories(path.toAbsolutePath().normalize())
    private val log = LoggerFactory.getLogger(javaClass)

    override fun save(webp: ByteArray): String {
        val key = "${UUID.randomUUID()}.webp"
        val file = resolve(key)
        val output = Files.newOutputStream(file, CREATE_NEW, WRITE)
        try {
            output.use { it.write(webp) }
        } catch (failure: IOException) {
            delete(key)
            throw failure
        }
        return key
    }

    override fun read(key: String): ByteArray? = try {
        Files.newInputStream(resolve(key), NOFOLLOW_LINKS).use { it.readBytes() }
    } catch (_: NoSuchFileException) {
        null
    }

    override fun delete(key: String) {
        try {
            Files.deleteIfExists(resolve(key))
        } catch (failure: IOException) {
            log.warn("Could not remove cover file {}", key, failure)
        }
    }

    private fun resolve(key: String): Path {
        val file = root.resolve(key).normalize()
        require(file.parent == root && file.fileName.toString() == key)
        return file
    }
}
