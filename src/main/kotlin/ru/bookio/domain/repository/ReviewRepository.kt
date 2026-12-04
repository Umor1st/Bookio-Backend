package ru.bookio.domain.repository

import java.time.Instant
import java.util.UUID
import ru.bookio.domain.model.BookRating
import ru.bookio.domain.model.CatalogPage
import ru.bookio.domain.model.CatalogPageRequest
import ru.bookio.domain.model.Review

interface ReviewRepository {
    fun list(bookId: UUID, page: CatalogPageRequest): CatalogPage<Review>
    fun find(studentId: UUID, bookId: UUID): Review?
    fun findBookIds(studentId: UUID, bookIds: Collection<UUID>): Set<UUID>
    fun insert(studentId: UUID, bookId: UUID, rating: Int, text: String, now: Instant)
    fun update(id: UUID, rating: Int, text: String, now: Instant)
    fun delete(studentId: UUID, bookId: UUID)
    fun rating(bookId: UUID): BookRating
}
