package ru.bookio.domain.repository

import java.time.Instant
import java.util.UUID
import ru.bookio.domain.model.*

data class IsbnOwner(val bookId: UUID, val archived: Boolean)

class IsbnWriteConflict(val isbn: String, cause: Throwable) : RuntimeException(cause)

interface BookRepository {
    fun <T> transaction(readOnly: Boolean = false, block: () -> T): T
    fun listBooks(query: BookQuery, now: Instant): CatalogPage<Book>
    fun listGenres(page: CatalogPageRequest): CatalogPage<Genre>
    fun find(id: UUID, now: Instant): Book?
    fun isArchived(id: UUID): Boolean?
    fun lock(id: UUID): Boolean
    fun expirePickupReservations(id: UUID, now: Instant, studentId: UUID? = null)
    fun findIsbnOwner(isbn: String): IsbnOwner?
    fun hasCover(key: String): Boolean
    fun insert(book: Book)
    fun update(book: Book, replaceAuthors: Boolean = false, replaceGenres: Boolean = false)
}
