package ru.bookio.presentation.routes

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.JsonObject
import ru.bookio.application.auth.AuthService
import ru.bookio.application.books.BookCoverService
import ru.bookio.application.books.BookService
import ru.bookio.domain.model.BookQuery
import ru.bookio.domain.model.BookSort
import ru.bookio.domain.model.Genre
import ru.bookio.domain.model.Role
import ru.bookio.presentation.mapper.*

internal fun Application.bookRoutes(auth: AuthService, books: BookService, covers: BookCoverService?, publicOrigin: String) {
    routing {
        route("/api/v1/books") {
            get {
                val user = auth.requireActiveRole(call.bearerToken(), Role.STUDENT, Role.LIBRARIAN)
                val query = call.request.queryParameters.bookQuery()
                call.respond(books.list(query, user.role).toDto { it.toSummaryDto(publicOrigin) })
            }
            post {
                auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                val input = call.receiveJson<JsonObject>().toBookFields()
                call.respond(HttpStatusCode.Created, books.create(input).toDetailDto(publicOrigin))
            }
            route("/{id}") {
                get {
                    val user = auth.requireActiveRole(call.bearerToken(), Role.STUDENT, Role.LIBRARIAN)
                    val detail = books.get(call.bookId(), user)
                    call.respond(detail.toDto(publicOrigin))
                }
                patch {
                    auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                    val id = call.bookId()
                    val patch = call.receiveJson<JsonObject>().toBookPatch()
                    call.respond(books.update(id, patch).toDetailDto(publicOrigin))
                }
                delete {
                    auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                    books.archive(call.bookId())
                    call.respond(HttpStatusCode.NoContent)
                }
                post("/restore") {
                    auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                    call.respond(books.restore(call.bookId()).toDetailDto(publicOrigin))
                }
                if (covers != null) post("/cover") {
                    auth.requireActiveRole(call.bearerToken(), Role.LIBRARIAN)
                    covers.replace(call.bookId(), call.receiveCover())
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
        get("/api/v1/genres") {
            auth.requireActiveRole(call.bearerToken(), Role.STUDENT, Role.LIBRARIAN)
            call.respond(books.listGenres(call.request.queryParameters.pageRequest()).toDto(Genre::toDto))
        }
        if (covers != null) publicCoverRoute(covers)
    }
}

internal fun RoutingCall.bookId() = parameters["id"]?.let(::requestUuid) ?: invalidRequest()

private fun Parameters.bookQuery() = BookQuery(
    page = pageRequest(),
    archived = single("archived")?.let { it.toBooleanStrictOrNull() ?: invalidRequest() } ?: false,
    sort = when (single("sort")) {
        null, "default" -> BookSort.DEFAULT
        "rating_asc" -> BookSort.RATING_ASC
        "rating_desc" -> BookSort.RATING_DESC
        else -> invalidRequest()
    },
    search = single("search"),
    genreIds = getAll("genreId").orEmpty().map(::requestUuid).toSet(),
    author = single("author"),
    year = integer("year"),
    publisher = single("publisher"),
)

private fun Parameters.integer(name: String) = single(name)?.let { it.toIntOrNull() ?: invalidRequest() }
