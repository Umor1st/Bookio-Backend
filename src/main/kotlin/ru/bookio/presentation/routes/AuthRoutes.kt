package ru.bookio.presentation.routes

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import ru.bookio.application.auth.AuthService
import ru.bookio.application.auth.DeleteOwnAccount
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.presentation.dto.DeleteOwnAccountRequest
import ru.bookio.presentation.dto.LoginRequest
import ru.bookio.presentation.dto.RegisterRequest
import ru.bookio.presentation.mapper.toDomain
import ru.bookio.presentation.mapper.toDto

private fun ApplicationCall.authClientAddress(trustedProxyAddress: String?): String {
    val peer = request.local.remoteAddress
    if (peer == trustedProxyAddress) {
        return request.headers.getAll("X-Bookio-Client-IP")?.singleOrNull()?.takeIf { it.isNotBlank() } ?: peer
    }
    return peer
}

fun Application.authRoutes(auth: AuthService, limiter: AuthRateLimiter, trustedProxyAddress: String?, deleteAccount: DeleteOwnAccount?) {
    routing {
        route("/api/v1/auth") {
            post("/register") {
                if (!limiter.allow(call.authClientAddress(trustedProxyAddress))) throw AuthError(AuthErrorCode.RATE_LIMITED)
                call.respond(HttpStatusCode.Created, auth.register(call.receiveJson<RegisterRequest>().toDomain()).toDto())
            }
            post("/login") {
                if (!limiter.allow(call.authClientAddress(trustedProxyAddress))) throw AuthError(AuthErrorCode.RATE_LIMITED)
                val request = call.receiveJson<LoginRequest>()
                call.respond(auth.login(request.login, request.password).toDto())
            }
            post("/logout") { auth.logout(call.bearerToken()); call.respond(HttpStatusCode.NoContent) }
            get("/me") { call.respond(auth.me(call.bearerToken()).toDto()) }
            if (deleteAccount != null) post("/me/delete") {
                val token = call.bearerToken()
                deleteAccount.execute(token) { call.receiveJson<DeleteOwnAccountRequest>().password }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
