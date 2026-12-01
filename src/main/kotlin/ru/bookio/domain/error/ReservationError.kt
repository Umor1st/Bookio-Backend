package ru.bookio.domain.error

enum class ReservationErrorCode {
    INVALID_DURATION, RESERVATION_NOT_FOUND, OVERDUE_BLOCK, ACTIVE_RESERVATION_EXISTS,
    BOOK_NOT_ACCEPTING_RESERVATIONS, NO_AVAILABLE_COPIES,
}

class ReservationError(val code: ReservationErrorCode) : RuntimeException()
