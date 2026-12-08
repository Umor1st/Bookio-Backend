package ru.bookio.application.reviews

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.bookio.application.books.requireValidPage
import ru.bookio.application.students.requireActiveForUpdate
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.error.BookNotFound
import ru.bookio.domain.error.ReviewNotAllowed
import ru.bookio.domain.model.BookRating
import ru.bookio.domain.model.CatalogPageRequest
import ru.bookio.domain.model.Review
import ru.bookio.domain.repository.BookRepository
import ru.bookio.domain.repository.ReservationRepository
import ru.bookio.domain.repository.ReviewRepository
import ru.bookio.domain.repository.StudentRepository

data class ReviewResult(val myReview: Review?, val rating: BookRating)

class ReviewService(
    private val books: BookRepository,
    private val reservations: ReservationRepository,
    private val reviews: ReviewRepository,
    private val clock: Clock,
    private val students: StudentRepository,
) {
    private val dispatcher = Dispatchers.IO.limitedParallelism(5)

    suspend fun list(bookId: UUID, page: CatalogPageRequest) = withContext(dispatcher) {
        requireValidPage(page)
        books.transaction(readOnly = true) {
            if (books.isArchived(bookId) != false) throw BookNotFound()
            reviews.list(bookId, page)
        }
    }

    suspend fun save(studentId: UUID, bookId: UUID, rating: Int, input: String): ReviewResult = withContext(dispatcher) {
        val text = input.trim()
        if (rating !in 1..5 || text.codePointCount(0, text.length) !in 1..1000 || '\u0000' in text) {
            throw AuthError(AuthErrorCode.INVALID_DATA)
        }
        books.transaction {
            students.requireActiveForUpdate(studentId, clock.instant())
            if (!books.lock(bookId) || books.isArchived(bookId) != false) throw BookNotFound()
            if (!reservations.hasIssued(studentId, bookId)) throw ReviewNotAllowed()
            val existing = reviews.find(studentId, bookId)
            val saved = if (existing != null && existing.rating == rating && existing.text == text) {
                existing
            } else {
                val now = clock.instant()
                if (existing == null) reviews.insert(studentId, bookId, rating, text, now)
                else reviews.update(existing.id, rating, text, now)
                checkNotNull(reviews.find(studentId, bookId))
            }
            ReviewResult(saved, reviews.rating(bookId))
        }
    }

    suspend fun delete(studentId: UUID, bookId: UUID): ReviewResult = withContext(dispatcher) {
        books.transaction {
            students.requireActiveForUpdate(studentId, clock.instant())
            if (!books.lock(bookId)) throw BookNotFound()
            reviews.delete(studentId, bookId)
            ReviewResult(null, reviews.rating(bookId))
        }
    }
}
