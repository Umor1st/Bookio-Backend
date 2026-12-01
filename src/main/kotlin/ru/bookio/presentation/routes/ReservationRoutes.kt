package ru.bookio.presentation.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import ru.bookio.application.auth.AuthService
import ru.bookio.application.reservations.ReservationService
import ru.bookio.domain.error.ReservationError
import ru.bookio.domain.error.ReservationErrorCode.INVALID_DURATION
import ru.bookio.domain.model.ReservationStatus
import ru.bookio.domain.model.Role
import ru.bookio.presentation.mapper.*

internal fun Application.reservationRoutes(auth: AuthService, reservations: ReservationService, publicOrigin: String) {
    routing {
        route("/api/v1/reservations") {
            post {
                val student = auth.requireActiveRole(call.bearerToken(), Role.STUDENT)
                val body = call.receiveJson<JsonObject>()
                if (body.keys != setOf("bookId", "requestedDurationDays")) invalidRequest()
                val bookId = (body["bookId"] as? JsonPrimitive)?.takeIf { it.isString }
                    ?.content?.let(::requestUuid) ?: invalidRequest()
                val duration = (body["requestedDurationDays"] as? JsonPrimitive)?.takeUnless { it.isString }
                    ?: invalidRequest()
                val days = duration.intOrNull ?: if (duration.content.toBigIntegerOrNull() != null) {
                    throw ReservationError(INVALID_DURATION)
                } else invalidRequest()
                val saved = reservations.create(student.id, bookId, days)
                call.respond(HttpStatusCode.Created, saved.toStudentDto(publicOrigin))
            }
            get {
                auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                val query = call.request.queryParameters
                val status = query.single("status")?.let { name ->
                    ReservationStatus.entries.firstOrNull { it.name == name } ?: invalidRequest()
                }
                call.respond(reservations.listForLibrarian(status, query.pageRequest()).toDto { it.toLibrarianDto(publicOrigin) })
            }
            get("/my") {
                val student = auth.requireActiveRole(call.bearerToken(), Role.STUDENT)
                val query = call.request.queryParameters
                val completed = when (query.single("group")) {
                    null, "active" -> false
                    "completed" -> true
                    else -> invalidRequest()
                }
                call.respond(reservations.listForStudent(student.id, completed, query.pageRequest()).toDto {
                    it.toStudentDto(publicOrigin)
                })
            }
            get("/{id}") {
                val viewer = auth.requireActiveRole(call.bearerToken(), Role.STUDENT, Role.LIBRARIAN)
                val id = call.parameters["id"]?.let(::requestUuid) ?: invalidRequest()
                val reservation = reservations.get(id, viewer.id, viewer.role)
                when (viewer.role) {
                    Role.STUDENT -> call.respond(reservation.toStudentDto(publicOrigin))
                    Role.LIBRARIAN -> call.respond(reservation.toLibrarianDto(publicOrigin))
                }
            }
        }
    }
}
