package ru.bookio.application.books

import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.bookio.domain.error.BookNotFound
import ru.bookio.domain.repository.BookRepository

internal const val MAX_COVER_BYTES = 2 * 1024 * 1024
internal const val MAX_COVER_PIXELS = 20_000_000L
internal const val MAX_COVER_SIDE = 1200

internal enum class CoverErrorCode { INVALID_IMAGE, PAYLOAD_TOO_LARGE, UNSUPPORTED_MEDIA_TYPE, COVER_NOT_FOUND }
internal class CoverError(val code: CoverErrorCode, cause: Throwable? = null) : RuntimeException(cause)

interface BookCoverStorage {
    fun save(webp: ByteArray): String
    fun read(key: String): ByteArray?
    fun delete(key: String)
}

fun interface BookCoverEncoder {
    fun encode(image: ByteArray): ByteArray
}

class BookCoverService(
    private val books: BookRepository,
    private val storage: BookCoverStorage,
    private val encoder: BookCoverEncoder,
    private val clock: Clock,
) {
    private val io = Dispatchers.IO.limitedParallelism(5)
    private val encoding = Dispatchers.Default.limitedParallelism(2)
    private val keyPattern = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.webp")

    suspend fun replace(id: UUID, image: ByteArray) {
        write(id, image, onlyIfMissing = false)
    }

    internal suspend fun addIfMissing(id: UUID, image: ByteArray): Boolean =
        write(id, image, onlyIfMissing = true)

    private suspend fun write(id: UUID, image: ByteArray, onlyIfMissing: Boolean): Boolean {
        if (image.size > MAX_COVER_BYTES) throw CoverError(CoverErrorCode.PAYLOAD_TOO_LARGE)
        val webp = withContext(encoding) { encoder.encode(image) }
        return withContext(io) {
            val current = books.transaction(readOnly = true) { activeBook(id, clock.instant()) }
            if (onlyIfMissing && current.coverKey != null) return@withContext false
            val key = storage.save(webp)
            val previous = try {
                books.transaction {
                    if (!books.lock(id)) throw BookNotFound()
                    val now = clock.instant()
                    val book = activeBook(id, now)
                    if (onlyIfMissing && book.coverKey != null) return@transaction null
                    books.update(book.copy(coverKey = key, updatedAt = now))
                    book
                }
            } catch (failure: Exception) {
                try {
                    // При обрыве связи во время фиксации транзакции ссылка на новый файл могла сохраниться.
                    if (!books.transaction(readOnly = true) { books.hasCover(key) }) storage.delete(key)
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
            if (previous == null) {
                storage.delete(key)
                return@withContext false
            }
            previous.coverKey?.takeIf(keyPattern::matches)?.let(storage::delete)
            true
        }
    }

    suspend fun read(key: String): ByteArray = withContext(io) {
        if (!keyPattern.matches(key) || !books.transaction(readOnly = true) { books.hasCover(key) }) {
            throw CoverError(CoverErrorCode.COVER_NOT_FOUND)
        }
        storage.read(key) ?: throw CoverError(CoverErrorCode.COVER_NOT_FOUND)
    }

    private fun activeBook(id: UUID, now: Instant) =
        books.find(id, now)?.takeIf { it.archivedAt == null } ?: throw BookNotFound()
}
