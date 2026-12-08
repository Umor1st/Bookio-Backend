package ru.bookio.presentation.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.respond
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ru.bookio.application.books.CoverError
import ru.bookio.application.books.CoverErrorCode
import ru.bookio.domain.error.*
import ru.bookio.presentation.dto.ErrorBody
import ru.bookio.presentation.dto.ErrorResponse

internal fun Application.installApiErrors() {
    install(StatusPages) {
        exception<AuthError> { call, error ->
            val (status, message) = when (error.code) {
                AuthErrorCode.RATE_LIMITED -> HttpStatusCode.TooManyRequests to "Too many requests. Try again later."
                AuthErrorCode.INVALID_DATA -> HttpStatusCode.BadRequest to "Invalid request data."
                AuthErrorCode.INVALID_CREDENTIALS -> HttpStatusCode.Unauthorized to "Incorrect login or password."
                AuthErrorCode.INVALID_SESSION -> HttpStatusCode.Unauthorized to "Session is missing or invalid. Sign in again."
                AuthErrorCode.LOGIN_ALREADY_EXISTS -> HttpStatusCode.Conflict to "This login is already in use."
                AuthErrorCode.FORBIDDEN -> HttpStatusCode.Forbidden to "This role cannot perform the operation."
                AuthErrorCode.ACCOUNT_NOT_APPROVED -> HttpStatusCode.Forbidden to "This operation requires an active account."
                AuthErrorCode.ACCOUNT_HAS_ACTIVE_RESERVATIONS ->
                    HttpStatusCode.Conflict to "Cancel active reservations and return borrowed books before deleting the account."
            }
            call.respond(status, ErrorResponse(ErrorBody(error.code.name, message)))
        }
        exception<StudentError> { call, error ->
            val (status, message) = when (error.code) {
                StudentErrorCode.STUDENT_NOT_FOUND -> HttpStatusCode.NotFound to "Student not found."
                StudentErrorCode.INVALID_ACCOUNT_STATE -> HttpStatusCode.Conflict to "The registration decision cannot be changed."
            }
            call.respond(status, ErrorResponse(ErrorBody(error.code.name, message)))
        }
        exception<BookNotFound> { call, _ ->
            call.respond(HttpStatusCode.NotFound, ErrorResponse(ErrorBody("BOOK_NOT_FOUND", "Book not found.")))
        }
        exception<ReviewNotAllowed> { call, _ ->
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(ErrorBody("REVIEW_NOT_ALLOWED", "A review requires a previous issue of this book.")),
            )
        }
        exception<BookConflict> { call, error ->
            val message = when (error.code) {
                BookConflictCode.STOCK_BELOW_COMMITTED -> "Stock cannot be lower than the number of committed copies."
                BookConflictCode.BOOK_HAS_ACTIVE_RESERVATIONS -> "The book has active reservations."
            }
            call.respond(HttpStatusCode.Conflict, ErrorResponse(ErrorBody(error.code.name, message)))
        }
        exception<ReservationError> { call, error ->
            val (status, message) = when (error.code) {
                ReservationErrorCode.INVALID_DURATION -> HttpStatusCode.BadRequest to "Choose a duration of 14 or 28 days."
                ReservationErrorCode.RESERVATION_NOT_FOUND -> HttpStatusCode.NotFound to "Reservation not found."
                ReservationErrorCode.OVERDUE_BLOCK -> HttpStatusCode.Conflict to "Return overdue books before making a reservation."
                ReservationErrorCode.ACTIVE_RESERVATION_EXISTS -> HttpStatusCode.Conflict to "An active reservation already exists."
                ReservationErrorCode.BOOK_NOT_ACCEPTING_RESERVATIONS -> HttpStatusCode.Conflict to "The book is not accepting reservations."
                ReservationErrorCode.NO_AVAILABLE_COPIES -> HttpStatusCode.Conflict to "There are no available copies."
                ReservationErrorCode.INVALID_RESERVATION_STATE -> HttpStatusCode.Conflict to "The reservation cannot be changed in its current state."
                ReservationErrorCode.PICKUP_EXPIRED -> HttpStatusCode.Conflict to "The pickup deadline has passed."
            }
            call.respond(status, ErrorResponse(ErrorBody(error.code.name, message)))
        }
        exception<CoverError> { call, error ->
            val (status, message) = when (error.code) {
                CoverErrorCode.INVALID_IMAGE -> HttpStatusCode.BadRequest to "Invalid image or pixel limit exceeded."
                CoverErrorCode.PAYLOAD_TOO_LARGE -> HttpStatusCode.PayloadTooLarge to "Image exceeds the file size limit."
                CoverErrorCode.UNSUPPORTED_MEDIA_TYPE ->
                    HttpStatusCode.UnsupportedMediaType to "Image must be JPEG, PNG or WebP."
                CoverErrorCode.COVER_NOT_FOUND -> HttpStatusCode.NotFound to "Cover not found."
            }
            call.respond(status, ErrorResponse(ErrorBody(error.code.name, message)))
        }
        exception<IsbnAlreadyExists> { call, error ->
            val details = buildJsonObject {
                put("bookId", error.bookId.toString())
                put("archived", error.archived)
            }
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(ErrorBody("ISBN_ALREADY_EXISTS", "ISBN already belongs to a catalog entry.", details)),
            )
        }
        exception<BadRequestException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(ErrorBody("INVALID_DATA", "Invalid request data.")))
        }
        exception<UnsupportedMediaTypeException> { call, _ ->
            call.respond(
                HttpStatusCode.UnsupportedMediaType,
                ErrorResponse(ErrorBody("UNSUPPORTED_MEDIA_TYPE", "Unsupported request content type.")),
            )
        }
        exception<CancellationException> { _, error -> throw error }
        exception<Exception> { call, error ->
            this@installApiErrors.log.error(
                "Unhandled request failure (type={}, causeType={}, location={})",
                error.javaClass.name,
                error.cause?.javaClass?.name,
                error.stackTrace.firstOrNull(),
            )
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse(ErrorBody("INTERNAL_ERROR", "Internal server error")))
        }
    }
}
