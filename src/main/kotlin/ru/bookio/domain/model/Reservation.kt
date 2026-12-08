package ru.bookio.domain.model

import java.time.Instant
import java.util.UUID

enum class ReservationStatus(val active: Boolean) {
    PROCESSING(true), APPROVED(true), ISSUED(true), OVERDUE(true), REJECTED(false), COMPLETED(false),
}

enum class CloseReason { RETURNED, CANCELLED_BY_STUDENT, CANCELLED_BY_LIBRARIAN, PICKUP_EXPIRED }

data class Reservation(
    val id: UUID,
    val studentId: UUID,
    val bookId: UUID,
    val status: ReservationStatus,
    val requestedDurationDays: Int,
    val createdAt: Instant,
    val approvedDurationDays: Int? = null,
    val approvedAt: Instant? = null,
    val pickupDeadlineAt: Instant? = null,
    val issuedAt: Instant? = null,
    val dueAt: Instant? = null,
    val closedAt: Instant? = null,
    val closeReason: CloseReason? = null,
    val rejectionReason: String? = null,
)

data class BookBrief(
    val id: UUID,
    val title: String,
    val authors: List<String>,
    val coverKey: String?,
    val archived: Boolean,
)

sealed interface ReservationStudent {
    val id: UUID
}

data class StudentBrief(
    override val id: UUID,
    val lastName: String,
    val firstName: String,
    val middleName: String?,
    val grade: Int,
    val classLetter: String,
) : ReservationStudent

data class DeletedStudentBrief(override val id: UUID) : ReservationStudent

data class ReservationView(
    val reservation: Reservation,
    val book: BookBrief,
    val student: ReservationStudent,
    val isFavorite: Boolean,
    val hasMyReview: Boolean,
)

data class BookOccupancy(val reserved: Int = 0, val borrowed: Int = 0) {
    val committed: Int get() = reserved + borrowed
}
