package ru.bookio.presentation.routes

import io.ktor.server.application.*
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import kotlinx.serialization.json.JsonObject
import ru.bookio.application.auth.AuthService
import ru.bookio.application.reviews.ReviewService
import ru.bookio.domain.model.Review
import ru.bookio.domain.model.Role
import ru.bookio.presentation.mapper.asInt
import ru.bookio.presentation.mapper.asText
import ru.bookio.presentation.mapper.toDto

internal fun Application.reviewRoutes(auth: AuthService, reviews: ReviewService) {
    routing {
        route("/api/v1/books/{id}") {
            get("/reviews") {
                auth.requireActiveRole(call.bearerToken(), Role.STUDENT, Role.LIBRARIAN)
                val page = call.request.queryParameters.pageRequest()
                call.respond(reviews.list(call.bookId(), page).toDto(Review::toDto))
            }
            put("/my-review") {
                val student = auth.requireActiveRole(call.bearerToken(), Role.STUDENT)
                val id = call.bookId()
                val input = call.receiveJson<JsonObject>()
                if (input.keys != setOf("rating", "text")) invalidRequest()
                val rating = input.getValue("rating").asInt()
                val text = input.getValue("text").asText()
                call.respond(reviews.save(student.id, id, rating, text).toDto())
            }
            delete("/my-review") {
                val student = auth.requireActiveRole(call.bearerToken(), Role.STUDENT)
                call.respond(reviews.delete(student.id, call.bookId()).toDto())
            }
        }
    }
}
