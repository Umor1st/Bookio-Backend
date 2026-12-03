package ru.bookio.presentation.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import ru.bookio.application.auth.AuthService
import ru.bookio.application.favorites.FavoriteService
import ru.bookio.domain.model.Role
import ru.bookio.presentation.mapper.toDto
import ru.bookio.presentation.mapper.toSummaryDto

internal fun Application.favoriteRoutes(auth: AuthService, favorites: FavoriteService, publicOrigin: String) {
    routing {
        route("/api/v1/favorites") {
            get {
                val student = auth.requireActiveRole(call.bearerToken(), Role.STUDENT)
                val page = call.request.queryParameters.pageRequest()
                call.respond(favorites.list(student.id, page).toDto { it.toSummaryDto(publicOrigin) })
            }
            put("/{bookId}") {
                val student = auth.requireActiveRole(call.bearerToken(), Role.STUDENT)
                favorites.add(student.id, call.favoriteBookId())
                call.respond(HttpStatusCode.NoContent)
            }
            delete("/{bookId}") {
                val student = auth.requireActiveRole(call.bearerToken(), Role.STUDENT)
                favorites.remove(student.id, call.favoriteBookId())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private fun RoutingCall.favoriteBookId() = parameters["bookId"]?.let(::requestUuid) ?: invalidRequest()
