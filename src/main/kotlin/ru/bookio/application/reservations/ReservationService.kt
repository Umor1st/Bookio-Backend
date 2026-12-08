package ru.bookio.application.reservations

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import ru.bookio.application.books.BookWrite
import ru.bookio.application.books.requireValidPage
import ru.bookio.application.students.requireActiveForUpdate
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.error.BookNotFound
import ru.bookio.domain.error.ReservationError
import ru.bookio.domain.error.ReservationErrorCode.*
import ru.bookio.domain.model.*
import ru.bookio.domain.repository.ActiveReservationWriteConflict
import ru.bookio.domain.repository.BookRepository
import ru.bookio.domain.repository.ReservationRepository
import ru.bookio.domain.repository.StudentRepository

class ReservationService(
    private val books: BookRepository,
    private val reservations: ReservationRepository,
    private val clock: Clock,
    private val students: StudentRepository,
) {
    private val dispatcher = Dispatchers.IO.limitedParallelism(5)
    private val bookWrite = BookWrite(books, clock)
    private val active = ReservationStatus.entries.filter { it.active }.toSet()
    private val closed = ReservationStatus.entries.filterNot { it.active }.toSet()

    suspend fun applyDueTransitions(): Unit = withContext(dispatcher) {
        val bookIds = books.transaction(readOnly = true) {
            reservations.findBooksWithDueTransitions(clock.instant())
        }
        for (bookId in bookIds) {
            ensureActive()
            books.transaction {
                if (!books.lock(bookId)) return@transaction
                ensureActive()
                val now = clock.instant()
                // Пока ожидали блокировку книги, статус или срок заявки мог измениться. Обе операции проверяют их заново.
                books.expirePickupReservations(bookId, now)
                reservations.markOverdueLoans(bookId, now)
            }
        }
    }

    suspend fun create(studentId: UUID, bookId: UUID, durationDays: Int): ReservationView = withContext(dispatcher) {
        requireValidDuration(durationDays)
        try {
            bookWrite.run(resolveBookId = {
                students.requireActiveForUpdate(studentId, clock.instant())
                bookId
            }) { book, now ->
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

    suspend fun approve(id: UUID, durationDays: Int): ReservationView {
        requireValidDuration(durationDays)
        return changeStatus(id) { reservation, now ->
            reservation.requireProcessing()
            reservation.copy(
                status = ReservationStatus.APPROVED,
                approvedDurationDays = durationDays,
                approvedAt = now,
                pickupDeadlineAt = now.plus(Duration.ofHours(72)),
            )
        }
    }

    suspend fun reject(id: UUID, reason: String?): ReservationView {
        val explanation = reason?.trim()?.takeIf { it.isNotEmpty() }
        if (explanation != null && ('\u0000' in explanation || explanation.codePointCount(0, explanation.length) > 500)) {
            throw AuthError(AuthErrorCode.INVALID_DATA)
        }
        return changeStatus(id) { reservation, now ->
            reservation.requireProcessing()
            reservation.copy(status = ReservationStatus.REJECTED, closedAt = now, rejectionReason = explanation)
        }
    }

    suspend fun cancel(id: UUID, viewerId: UUID, role: Role): ReservationView {
        val studentId = viewerId.takeIf { role == Role.STUDENT }
        return changeStatus(id, studentId) { reservation, now ->
            reservation.requirePickupNotExpired()
            if (reservation.status != ReservationStatus.PROCESSING && reservation.status != ReservationStatus.APPROVED) {
                throw ReservationError(INVALID_RESERVATION_STATE)
            }
            val reason = when (role) {
                Role.STUDENT -> CloseReason.CANCELLED_BY_STUDENT
                Role.LIBRARIAN -> CloseReason.CANCELLED_BY_LIBRARIAN
            }
            reservation.copy(status = ReservationStatus.COMPLETED, closedAt = now, closeReason = reason)
        }
    }

    suspend fun issue(id: UUID): ReservationView = changeStatus(id) { reservation, now ->
        reservation.requirePickupNotExpired()
        if (reservation.status != ReservationStatus.APPROVED) throw ReservationError(INVALID_RESERVATION_STATE)
        val duration = Duration.ofDays(checkNotNull(reservation.approvedDurationDays).toLong())
        reservation.copy(status = ReservationStatus.ISSUED, issuedAt = now, dueAt = now.plus(duration))
    }

    suspend fun complete(id: UUID): ReservationView = changeStatus(id) { reservation, now ->
        if (reservation.status != ReservationStatus.ISSUED && reservation.status != ReservationStatus.OVERDUE) {
            throw ReservationError(INVALID_RESERVATION_STATE)
        }
        reservation.copy(status = ReservationStatus.COMPLETED, closedAt = now, closeReason = CloseReason.RETURNED)
    }

    private suspend fun changeStatus(
        id: UUID,
        studentId: UUID? = null,
        transition: (Reservation, Instant) -> Reservation,
    ): ReservationView = withContext(dispatcher) {
        // Состояние заявки проверяем под блокировкой книги. При отмене учеником сначала блокируем его запись.
        bookWrite.run(resolveBookId = {
            if (studentId != null) students.requireActiveForUpdate(studentId, clock.instant())
            reservations.findBookId(id, studentId) ?: throw ReservationError(RESERVATION_NOT_FOUND)
        }) { _, now ->
            val current = reservations.find(id, studentId, now) ?: throw ReservationError(RESERVATION_NOT_FOUND)
            val changed = transition(current.reservation, now)
            reservations.updateTransition(changed)
            current.copy(reservation = changed)
        }
    }

    private fun requireValidDuration(days: Int) {
        if (days != 14 && days != 28) throw ReservationError(INVALID_DURATION)
    }

    private fun Reservation.requireProcessing() {
        if (status != ReservationStatus.PROCESSING) throw ReservationError(INVALID_RESERVATION_STATE)
    }

    private fun Reservation.requirePickupNotExpired() {
        if (closeReason == CloseReason.PICKUP_EXPIRED) throw ReservationError(PICKUP_EXPIRED)
    }

    private suspend fun list(studentId: UUID?, statuses: Set<ReservationStatus>, page: CatalogPageRequest) =
        withContext(dispatcher) {
            requireValidPage(page)
            books.transaction(readOnly = true) { reservations.list(studentId, statuses, page, clock.instant()) }
        }
}
