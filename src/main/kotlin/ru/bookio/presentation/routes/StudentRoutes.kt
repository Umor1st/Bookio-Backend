package ru.bookio.presentation.routes

import io.ktor.server.application.*
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import java.util.UUID
import ru.bookio.application.auth.AuthService
import ru.bookio.application.students.StudentApprovalDecision
import ru.bookio.application.students.StudentService
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.model.AccountStatus
import ru.bookio.domain.model.Role
import ru.bookio.presentation.dto.UpdateStudentStatusRequest
import ru.bookio.presentation.mapper.toDto

internal fun Application.studentRoutes(auth: AuthService, students: StudentService) {
    routing {
        route("/api/v1/students") {
            get {
                auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                val params = call.request.queryParameters
                val status = params["accountStatus"]?.let { value ->
                    AccountStatus.entries.find { it.name == value } ?: invalidStudentRequest()
                }
                val limit = params["limit"]?.let { value ->
                    value.toIntOrNull()?.takeIf { it in 1..100 } ?: invalidStudentRequest()
                } ?: 20
                val offset = params["offset"]?.let { value ->
                    value.toIntOrNull()?.takeIf { it >= 0 } ?: invalidStudentRequest()
                } ?: 0
                call.respond(students.list(status, limit, offset).toDto())
            }
            patch("/{id}/status") {
                auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                val id = studentId(call.parameters["id"] ?: invalidStudentRequest())
                val status = call.receiveJson<UpdateStudentStatusRequest>().status
                val decision = StudentApprovalDecision.entries.find { it.status.name == status }
                    ?: invalidStudentRequest()
                call.respond(students.decide(id, decision).toDto())
            }
        }
    }
}

private fun studentId(value: String): UUID {
    val id = try {
        UUID.fromString(value)
    } catch (_: IllegalArgumentException) {
        invalidStudentRequest()
    }
    if (!id.toString().equals(value, ignoreCase = true)) invalidStudentRequest()
    return id
}

private fun invalidStudentRequest(): Nothing = throw AuthError(AuthErrorCode.INVALID_DATA)
