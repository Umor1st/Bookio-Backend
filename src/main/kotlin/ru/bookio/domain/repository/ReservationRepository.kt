package ru.bookio.domain.repository

import java.time.Instant
import java.util.UUID
import ru.bookio.domain.model.*

class ActiveReservationWriteConflict(cause: Throwable) : RuntimeException(cause)

interface ReservationRepository {
    fun findBooksWithActiveReservations(studentId: UUID): List<UUID>
    fun hasEffectiveActiveReservations(studentId: UUID, now: Instant): Boolean
    fun clearRejectionReasons(studentId: UUID)
    fun findBooksWithDueTransitions(now: Instant): List<UUID>
    fun markOverdueLoans(bookId: UUID, now: Instant)
    fun hasOverdue(studentId: UUID, now: Instant): Boolean
    fun hasActive(studentId: UUID, bookId: UUID): Boolean
    fun hasIssued(studentId: UUID, bookId: UUID): Boolean
    fun insert(reservation: Reservation)
    fun findBookId(id: UUID, studentId: UUID?): UUID?
    fun updateTransition(reservation: Reservation)
    fun find(id: UUID, studentId: UUID?, now: Instant): ReservationView?
    fun list(
        studentId: UUID?,
        statuses: Set<ReservationStatus>,
        page: CatalogPageRequest,
        now: Instant,
    ): CatalogPage<ReservationView>
}
