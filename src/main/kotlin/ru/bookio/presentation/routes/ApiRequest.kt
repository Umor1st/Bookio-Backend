package ru.bookio.presentation.routes

import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.UnsupportedMediaTypeException
import io.ktor.server.request.*
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode

private val bearerPattern = Regex("(?i)^Bearer ([A-Za-z0-9_-]{43})$")

internal fun ApplicationCall.bearerToken(): String = request.headers[HttpHeaders.Authorization]
    ?.let { bearerPattern.matchEntire(it)?.groupValues?.get(1) } ?: throw AuthError(AuthErrorCode.INVALID_SESSION)

internal suspend inline fun <reified T : Any> ApplicationCall.receiveJson(): T {
    val contentType = request.contentType()
    if (!contentType.match(ContentType.Application.Json)) throw UnsupportedMediaTypeException(contentType)
    return receive()
}
