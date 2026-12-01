package ru.bookio.application.reservations

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.bookio.application.books.BookWrite
import ru.bookio.application.books.requireValidPage
import ru.bookio.domain.error.BookNotFound
import ru.bookio.domain.error.ReservationError
import ru.bookio.domain.error.ReservationErrorCode.*
import ru.bookio.domain.model.*
import ru.bookio.domain.repository.ActiveReservationWriteConflict
import ru.bookio.domain.repository.BookRepository
import ru.bookio.domain.repository.ReservationRepository

class ReservationService(
    private val books: BookRepository,
    private val reservations: ReservationRepository,
    private val clock: Clock,
) {
    private val dispatcher = Dispatchers.IO.limitedParallelism(5)
    private val bookWrite = BookWrite(books, clock)
    private val active = ReservationStatus.entries.filter { it.active }.toSet()
    private val closed = ReservationStatus.entries.filterNot { it.active }.toSet()

    suspend fun create(studentId: UUID, bookId: UUID, durationDays: Int): ReservationView = withContext(dispatcher) {
        if (durationDays != 14 && durationDays != 28) throw ReservationError(INVALID_DURATION)
        try {
            bookWrite.run(bookId) { book, now ->
                if (book.archivedAt != null) throw BookNotFound()
                if (reservations.hasOverdue(studentId, now)) throw ReservationError(OVERDUE_BLOCK)
                if (reservations.hasActive(studentId, bookId)) throw ReservationError(ACTIVE_RESERVATION_EXISTS)
                if (!book.fields.acceptingReservations) throw ReservationError(BOOK_NOT_ACCEPTING_RESERVATIONS)
                if (book.availableCopies <= 0) throw ReservationError(NO_AVAILABLE_COPIES)

                val reservation = Reservation(
                    UUID.randomUUID(), studentId, bookId, ReservationStatus.PROCESSING, durationDays, now,
                )
                reservations.insert(reservation)
                checkNotNull(reservations.find(reservation.id, studentId, now))
            }
        } catch (_: ActiveReservationWriteConflict) {
            throw ReservationError(ACTIVE_RESERVATION_EXISTS)
        }
    }

    suspend fun listForStudent(studentId: UUID, completed: Boolean, page: CatalogPageRequest) =
        list(studentId, if (completed) closed else active, page)

    suspend fun listForLibrarian(status: ReservationStatus?, page: CatalogPageRequest) =
        list(null, status?.let(::setOf) ?: active, page)

    suspend fun get(id: UUID, viewerId: UUID, role: Role): ReservationView = withContext(dispatcher) {
        books.transaction(readOnly = true) {
            reservations.find(id, viewerId.takeIf { role == Role.STUDENT }, clock.instant())
                ?: throw ReservationError(RESERVATION_NOT_FOUND)
        }
    }

    private suspend fun list(studentId: UUID?, statuses: Set<ReservationStatus>, page: CatalogPageRequest) =
        withContext(dispatcher) {
            requireValidPage(page)
            books.transaction(readOnly = true) { reservations.list(studentId, statuses, page, clock.instant()) }
        }
}
