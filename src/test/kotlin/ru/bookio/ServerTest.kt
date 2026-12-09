package ru.bookio

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ru.bookio.presentation.routes.healthRoutes
import ru.bookio.presentation.routes.legalRoutes

class ServerTest {
    @Test
    fun healthResponds() = testApplication {
        application { healthRoutes() }
        val response = client.get("/health")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("OK", response.bodyAsText())
    }

    @Test
    fun legalPagesAndStylesArePublic() = testApplication {
        application { legalRoutes() }
        val pages = mapOf(
            "/legal/user-agreement" to "Пользовательское соглашение",
            "/legal/personal-data-processing-policy" to "Политика обработки персональных данных",
            "/legal/consent-to-personal-data-processing" to "Согласие на обработку персональных данных",
        )
        val index = client.get("/legal")
        assertEquals(HttpStatusCode.OK, index.status)
        val links = index.bodyAsText()
        for ((path, title) in pages) {
            assertTrue("""href="$path"""" in links, path)
            val response = client.get(path)
            assertEquals(HttpStatusCode.OK, response.status, path)
            assertEquals(ContentType.Text.Html, response.contentType()?.withoutParameters(), path)
            val html = response.bodyAsText()
            assertTrue(title in html, path)
            assertTrue("""href="/legal/bookio.css"""" in html, path)
        }
        val css = client.get("/legal/bookio.css")
        assertEquals(HttpStatusCode.OK, css.status)
        assertEquals(ContentType.Text.CSS, css.contentType()?.withoutParameters())
        assertEquals(HttpStatusCode.NotFound, client.get("/legal/unknown-document").status)
    }
}
