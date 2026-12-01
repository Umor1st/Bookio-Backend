package ru.bookio.presentation.routes

import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.UnsupportedMediaTypeException
import io.ktor.server.request.*
import java.util.UUID
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.model.CatalogPageRequest

private val bearerPattern = Regex("(?i)^Bearer ([A-Za-z0-9_-]{43})$")

internal fun ApplicationCall.bearerToken(): String = request.headers[HttpHeaders.Authorization]
    ?.let { bearerPattern.matchEntire(it)?.groupValues?.get(1) } ?: throw AuthError(AuthErrorCode.INVALID_SESSION)

internal suspend inline fun <reified T : Any> ApplicationCall.receiveJson(): T {
    val contentType = request.contentType()
    if (!contentType.match(ContentType.Application.Json)) throw UnsupportedMediaTypeException(contentType)
    return receive()
}

internal fun requestUuid(value: String): UUID {
    val id = try {
        UUID.fromString(value)
    } catch (_: IllegalArgumentException) {
        invalidRequest()
    }
    if (!id.toString().equals(value, ignoreCase = true)) invalidRequest()
    return id
}

internal fun Parameters.pageRequest() = CatalogPageRequest(
    limit = single("limit")?.let { it.toIntOrNull() ?: invalidRequest() } ?: 20,
    offset = single("offset")?.let { it.toIntOrNull() ?: invalidRequest() } ?: 0,
)

internal fun Parameters.single(name: String) =
    getAll(name)?.let { it.singleOrNull() ?: invalidRequest() }

internal fun invalidRequest(): Nothing = throw AuthError(AuthErrorCode.INVALID_DATA)
