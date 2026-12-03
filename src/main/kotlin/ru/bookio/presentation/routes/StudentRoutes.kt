package ru.bookio.presentation.routes

import io.ktor.http.Parameters
import io.ktor.server.application.*
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import kotlinx.serialization.json.JsonObject
import ru.bookio.application.auth.AuthService
import ru.bookio.application.students.StudentApprovalDecision
import ru.bookio.application.students.StudentService
import ru.bookio.domain.model.AccountStatus
import ru.bookio.domain.model.Role
import ru.bookio.domain.model.StudentQuery
import ru.bookio.presentation.dto.UpdateStudentStatusRequest
import ru.bookio.presentation.mapper.toDto
import ru.bookio.presentation.mapper.toStudentPatch

internal fun Application.studentRoutes(auth: AuthService, students: StudentService) {
    routing {
        route("/api/v1/students") {
            get {
                auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                call.respond(students.list(call.request.queryParameters.studentQuery()).toDto())
            }
            route("/{id}") {
                get {
                    auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                    call.respond(students.get(call.studentId()).toDto())
                }
                patch {
                    auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                    val id = call.studentId()
                    val patch = call.receiveJson<JsonObject>().toStudentPatch()
                    call.respond(students.update(id, patch).toDto())
                }
            }
            patch("/{id}/status") {
                auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                val id = call.studentId()
                val status = call.receiveJson<UpdateStudentStatusRequest>().status
                val decision = StudentApprovalDecision.entries.find { it.status.name == status }
                    ?: invalidRequest()
                call.respond(students.decide(id, decision).toDto())
            }
        }
    }
}

private fun RoutingCall.studentId() = parameters["id"]?.let(::requestUuid) ?: invalidRequest()

private fun Parameters.studentQuery() = StudentQuery(
    status = single("accountStatus")?.let { value ->
        AccountStatus.entries.find { it.name == value } ?: invalidRequest()
    },
    grade = single("grade")?.let { it.toIntOrNull() ?: invalidRequest() },
    classLetter = single("classLetter"),
    overdueOnly = single("overdueOnly")?.let { it.toBooleanStrictOrNull() ?: invalidRequest() } ?: false,
    page = pageRequest(),
)
