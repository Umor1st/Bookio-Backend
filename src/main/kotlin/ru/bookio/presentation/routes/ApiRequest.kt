package ru.bookio.presentation.routes

import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.UnsupportedMediaTypeException
import io.ktor.server.request.*
import io.ktor.utils.io.readBuffer
import java.util.UUID
import kotlinx.io.readString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.model.CatalogPageRequest

private val bearerPattern = Regex("(?i)^Bearer ([A-Za-z0-9_-]{43})$")

internal fun ApplicationCall.bearerToken(): String = request.headers[HttpHeaders.Authorization]
    ?.let { bearerPattern.matchEntire(it)?.groupValues?.get(1) } ?: throw AuthError(AuthErrorCode.INVALID_SESSION)

internal suspend inline fun <reified T : Any> ApplicationCall.receiveJson(): T {
    requireJsonContentType()
    return receive()
}

internal suspend fun ApplicationCall.receiveOptionalJsonObject(): JsonObject? {
    val body = receiveChannel()
    if (!body.awaitContent()) return null
    requireJsonContentType()
    val text = body.readBuffer().readString()
    return try {
        Json.parseToJsonElement(text) as? JsonObject ?: invalidRequest()
    } catch (_: SerializationException) {
        invalidRequest()
    }
}

internal fun ApplicationCall.requireJsonContentType() {
    val contentType = request.contentType()
    if (!contentType.match(ContentType.Application.Json)) throw UnsupportedMediaTypeException(contentType)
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
