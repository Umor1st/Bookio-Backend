package ru.bookio.domain.repository

import ru.bookio.domain.model.Book
import ru.bookio.domain.model.CatalogPage
import ru.bookio.domain.model.CatalogPageRequest
import java.time.Instant
import java.util.*

interface FavoriteRepository {
    fun list(studentId: UUID, page: CatalogPageRequest, now: Instant): CatalogPage<Book>
    fun findBookIds(studentId: UUID, bookIds: Collection<UUID>): Set<UUID>
    fun add(studentId: UUID, bookId: UUID)
    fun remove(studentId: UUID, bookId: UUID)
}
