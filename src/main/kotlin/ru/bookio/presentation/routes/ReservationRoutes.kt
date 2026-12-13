package ru.bookio.presentation.routes

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import ru.bookio.application.auth.AuthService
import ru.bookio.application.reservations.ReservationService
import ru.bookio.domain.error.ReservationError
import ru.bookio.domain.error.ReservationErrorCode.INVALID_DURATION
import ru.bookio.domain.model.ReservationStatus
import ru.bookio.domain.model.Role
import ru.bookio.presentation.mapper.toDto
import ru.bookio.presentation.mapper.toLibrarianDto
import ru.bookio.presentation.mapper.toStudentDto

internal fun Application.reservationRoutes(auth: AuthService, reservations: ReservationService, publicOrigin: String) {
    routing {
        route("/api/v1/reservations") {
            post {
                val student = auth.requireActiveRole(call.bearerToken(), Role.STUDENT)
                val body = call.receiveJson<JsonObject>()
                if (body.keys != setOf("bookId", "requestedDurationDays")) invalidRequest()
                val bookId = (body["bookId"] as? JsonPrimitive)?.takeIf { it.isString }
                    ?.content?.let(::requestUuid) ?: invalidRequest()
                val saved = reservations.create(student.id, bookId, body.duration("requestedDurationDays"))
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
                val reservation = reservations.get(call.reservationId(), viewer.id, viewer.role)
                when (viewer.role) {
                    Role.STUDENT -> call.respond(reservation.toStudentDto(publicOrigin))
                    Role.LIBRARIAN -> call.respond(reservation.toLibrarianDto(publicOrigin))
                }
            }
            post("/{id}/approve") {
                auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                val id = call.reservationId()
                val body = call.receiveOptionalJsonObject() ?: invalidRequest()
                if (body.keys != setOf("approvedDurationDays")) invalidRequest()
                val saved = reservations.approve(id, body.duration("approvedDurationDays"))
                call.respond(saved.toLibrarianDto(publicOrigin))
            }
            post("/{id}/reject") {
                auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                val id = call.reservationId()
                val body = call.receiveOptionalJsonObject()
                if (body != null && body.keys.any { it != "reason" }) invalidRequest()
                val reason = when (val value = body?.get("reason")) {
                    null, JsonNull -> null
                    is JsonPrimitive -> value.takeIf { it.isString }?.content ?: invalidRequest()
                    else -> invalidRequest()
                }
                call.respond(reservations.reject(id, reason).toLibrarianDto(publicOrigin))
            }
            post("/{id}/cancel") {
                val viewer = auth.requireActiveRole(call.bearerToken(), Role.STUDENT, Role.LIBRARIAN)
                val saved = reservations.cancel(call.reservationId(), viewer.id, viewer.role)
                when (viewer.role) {
                    Role.STUDENT -> call.respond(saved.toStudentDto(publicOrigin))
                    Role.LIBRARIAN -> call.respond(saved.toLibrarianDto(publicOrigin))
                }
            }
            post("/{id}/issue") {
                auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                call.respond(reservations.issue(call.reservationId()).toLibrarianDto(publicOrigin))
            }
            post("/{id}/complete") {
                auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                call.respond(reservations.complete(call.reservationId()).toLibrarianDto(publicOrigin))
            }
        }
    }
}

private fun ApplicationCall.reservationId() = parameters["id"]?.let(::requestUuid) ?: invalidRequest()

private fun JsonObject.duration(field: String): Int {
    val value = (get(field) as? JsonPrimitive)?.takeUnless { it.isString } ?: invalidRequest()
    return value.intOrNull ?: if (value.content.toBigIntegerOrNull() != null) {
        throw ReservationError(INVALID_DURATION)
    } else invalidRequest()
}
