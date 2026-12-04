package ru.bookio.presentation.mapper

import ru.bookio.domain.model.BookBrief
import ru.bookio.domain.model.ReservationView
import ru.bookio.domain.model.StudentBrief
import ru.bookio.presentation.dto.*

internal fun ReservationView.toStudentDto(publicOrigin: String) = reservation.run {
    StudentReservationDto(
        id = id.toString(),
        bookId = bookId.toString(),
        status = status.name,
        requestedDurationDays = requestedDurationDays,
        approvedDurationDays = approvedDurationDays,
        createdAt = createdAt.toString(),
        approvedAt = approvedAt?.toString(),
        pickupDeadlineAt = pickupDeadlineAt?.toString(),
        issuedAt = issuedAt?.toString(),
        dueAt = dueAt?.toString(),
        closedAt = closedAt?.toString(),
        closeReason = closeReason?.name,
        book = this@toStudentDto.book.toDto(publicOrigin),
        rejectionReason = rejectionReason,
        isFavorite = this@toStudentDto.isFavorite,
        hasMyReview = this@toStudentDto.hasMyReview,
    )
}

internal fun ReservationView.toLibrarianDto(publicOrigin: String) = reservation.run {
    LibrarianReservationDto(
        id = id.toString(),
        bookId = bookId.toString(),
        status = status.name,
        requestedDurationDays = requestedDurationDays,
        approvedDurationDays = approvedDurationDays,
        createdAt = createdAt.toString(),
        approvedAt = approvedAt?.toString(),
        pickupDeadlineAt = pickupDeadlineAt?.toString(),
        issuedAt = issuedAt?.toString(),
        dueAt = dueAt?.toString(),
        closedAt = closedAt?.toString(),
        closeReason = closeReason?.name,
        book = this@toLibrarianDto.book.toDto(publicOrigin),
        rejectionReason = rejectionReason,
        student = this@toLibrarianDto.student.toDto(),
    )
}

private fun BookBrief.toDto(publicOrigin: String) =
    BookBriefDto(id.toString(), title, authors, coverUrl(coverKey, publicOrigin), archived)

private fun StudentBrief.toDto() =
    StudentBriefDto(id.toString(), lastName, firstName, middleName, grade, classLetter)
