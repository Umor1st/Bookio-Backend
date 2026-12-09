package ru.bookio.presentation.routes

import io.ktor.server.application.Application
import io.ktor.server.response.respondResource
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing

internal fun Application.legalRoutes() {
    routing {
        route("/legal") {
            get { call.respondResource("legal/index.html") }
            get("/user-agreement") { call.respondResource("legal/user-agreement.html") }
            get("/personal-data-processing-policy") { call.respondResource("legal/personal-data-processing-policy.html") }
            get("/consent-to-personal-data-processing") { call.respondResource("legal/consent-to-personal-data-processing.html") }
            get("/bookio.css") { call.respondResource("legal/bookio.css") }
        }
    }
}
