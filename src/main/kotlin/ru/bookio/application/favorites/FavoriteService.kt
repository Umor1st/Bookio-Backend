package ru.bookio.application.favorites

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.bookio.application.books.requireValidPage
import ru.bookio.application.students.requireActiveForUpdate
import ru.bookio.domain.error.BookNotFound
import ru.bookio.domain.model.CatalogPageRequest
import ru.bookio.domain.repository.BookRepository
import ru.bookio.domain.repository.FavoriteRepository
import ru.bookio.domain.repository.StudentRepository

class FavoriteService(
    private val books: BookRepository,
    private val favorites: FavoriteRepository,
    private val clock: Clock,
    private val students: StudentRepository,
) {
    private val dispatcher = Dispatchers.IO.limitedParallelism(5)

    suspend fun list(studentId: UUID, page: CatalogPageRequest) = withContext(dispatcher) {
        requireValidPage(page)
        books.transaction(readOnly = true) { favorites.list(studentId, page, clock.instant()) }
    }

    suspend fun add(studentId: UUID, bookId: UUID) = withContext(dispatcher) {
        books.transaction {
            students.requireActiveForUpdate(studentId, clock.instant())
            if (!books.lock(bookId) || books.isArchived(bookId) != false) throw BookNotFound()
            favorites.add(studentId, bookId)
        }
    }

    suspend fun remove(studentId: UUID, bookId: UUID) = withContext(dispatcher) {
        books.transaction {
            students.requireActiveForUpdate(studentId, clock.instant())
            if (books.isArchived(bookId) == null) throw BookNotFound()
            favorites.remove(studentId, bookId)
        }
    }
}
