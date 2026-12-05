package ru.bookio

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.ChannelProvider
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.imageio.ImageIO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.testcontainers.postgresql.PostgreSQLContainer
import ru.bookio.application.auth.AuthService
import ru.bookio.application.auth.CreateLibrarian
import ru.bookio.application.auth.CreateLibrarianResult
import ru.bookio.application.books.BookCoverService
import ru.bookio.application.books.BookService
import ru.bookio.application.books.MAX_COVER_BYTES
import ru.bookio.application.students.StudentApprovalDecision
import ru.bookio.application.students.StudentService
import ru.bookio.bootstrap.configureServer
import ru.bookio.domain.model.Book
import ru.bookio.domain.model.BookFields
import ru.bookio.domain.model.Registration
import ru.bookio.infrastructure.database.*
import ru.bookio.infrastructure.security.BCryptPasswordHasher
import ru.bookio.infrastructure.security.SecureTokens
import ru.bookio.infrastructure.storage.FileBookCoverStorage
import ru.bookio.infrastructure.storage.WebpBookCoverEncoder

class BookCatalogPostgresTest {
    @TempDir
    lateinit var coverDirectory: Path

    private val clock = Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC)
    private val books = "/api/v1/books"
    private val genres = "/api/v1/genres"

    @Test
    fun catalogContract() = withCatalog { db, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val student = auth.register(registration("student"))
        val pending = auth.register(registration("pending"))
        val rejected = auth.register(registration("rejected"))
        students.decide(student.user.id, StudentApprovalDecision.APPROVE)
        students.decide(rejected.user.id, StudentApprovalDecision.REJECT)

        testApplication {
            val repository = PostgresBookRepository(db.database)
            application { configureServer(auth, books = bookService(repository)) }
            for (path in listOf(books, "$books/${UUID.randomUUID()}", genres)) {
                client.get(path).error(HttpStatusCode.Unauthorized, "INVALID_SESSION")
                for (token in listOf(pending.token, rejected.token)) {
                    client.read(path, token).error(HttpStatusCode.Forbidden, "ACCOUNT_NOT_APPROVED")
                }
            }
            val first = client.create(librarian, bookInput()).json(HttpStatusCode.Created)
            val id = first.text("id")
            val path = "$books/$id"
            assertEquals("100%_ книга", first.text("title"))
            assertEquals(listOf("Анна Смирнова", "Борис Петров"), first.strings("authors"))
            assertEquals(listOf("Детектив", "Фантастика"), first.strings("genres"))
            assertEquals("9780306406157", first.text("isbn"))
            assertEquals("Серия", first.text("series"))
            assertEquals("Книжный дом", first.text("publisher"))
            assertEquals(2020, first.int("publicationYear"))
            assertEquals(4, first.int("availableCopies"))
            for (field in listOf("reservedCopies", "borrowedCopies", "reviewCount")) assertEquals(0, first.int(field))
            for (field in listOf("coverUrl", "averageRating", "archivedAt", "myReview")) assertEquals(JsonNull, first[field])
            for (field in listOf("isFavorite", "canReview")) assertEquals(false, first.getValue(field).jsonPrimitive.boolean)
            assertEquals(clock.instant().toString(), first.text("createdAt"))
            assertEquals(first, client.read(path, student.token).json(HttpStatusCode.OK))

            val other = client.create(librarian, bookInput(
                title = "Ещё книга", genres = """[" фантастика "]""", isbn = "0-8044-2957-x",
            )).json(HttpStatusCode.Created)
            val otherId = other.text("id")
            assertEquals("9780804429573", other.text("isbn"))
            assertEquals(listOf("Фантастика"), other.strings("genres"))
            val outside = client.create(librarian, bookInput(
                title = "Третья книга", genres = """["Приключения"]""", isbn = "", publisher = "Другое издательство",
            )).json(HttpStatusCode.Created)
            assertEquals(JsonNull, outside["isbn"])

            fun ids(list: JsonObject) = list.items().map { it.text("id") }
            for (term in listOf(" смирНОВА ", " ПЕТРОВ ", "%_", " кНиГа ")) {
                val matches = client.get(books) {
                    bearerAuth(student.token)
                    parameter("search", term)
                }.json(HttpStatusCode.OK)
                assertTrue(id in ids(matches), term)
                if (term == "%_") assertEquals(listOf(id), ids(matches))
            }
            val filters = client.get(books) {
                bearerAuth(student.token)
                parameter("author", " БОРИС ПЕТРОВ ")
                parameter("publisher", " кНИЖНЫЙ дОМ ")
                parameter("year", 2020)
                parameter("search", "смирнова")
            }.json(HttpStatusCode.OK)
            assertEquals(setOf(id, otherId), ids(filters).toSet())
            val partialAuthor = client.get(books) {
                bearerAuth(student.token)
                parameter("author", "Петров")
            }.json(HttpStatusCode.OK)
            assertEquals(0, partialAuthor.int("total"))
            assertEquals(0, client.read("$books?year=2021", student.token).json(HttpStatusCode.OK).int("total"))

            val byName = client.read(genres, student.token).json(HttpStatusCode.OK).items()
            assertEquals(listOf("Детектив", "Приключения", "Фантастика"), byName.map { it.text("name") })
            val genrePage = client.read("$genres?limit=1&offset=1", student.token).json(HttpStatusCode.OK)
            assertEquals(3, genrePage.int("total"))
            assertEquals("Приключения", genrePage.items().single().text("name"))
            val detective = byName.first().text("id")
            val fantasy = byName.last().text("id")
            val filtersUrl = "$books?genreId=$detective&genreId=$fantasy&genreId=${UUID.randomUUID()}&limit=1"
            val sorted = listOf(id, otherId).sorted()
            // При равном рейтинге сортировки должны дать разный порядок, поэтому большему UUID даём более позднюю дату.
            transaction(db.database) {
                exec("UPDATE books SET created_at = created_at + interval '1 second' WHERE id = '${sorted.last()}'")
            }
            val page = client.read(filtersUrl, student.token).json(HttpStatusCode.OK)
            assertEquals(2, page.int("total"))
            assertEquals(1, page.int("limit"))
            assertEquals(0, page.int("offset"))
            assertEquals(listOf(sorted.last()), ids(page))
            assertEquals(listOf(sorted.first()), ids(client.read("$filtersUrl&offset=1", student.token).json(HttpStatusCode.OK)))
            for (sort in listOf("rating_asc", "rating_desc")) {
                val rated = client.read("$filtersUrl&sort=$sort", student.token).json(HttpStatusCode.OK)
                assertEquals(listOf(sorted.first()), ids(rated))
            }

            assertIsbnConflict(client.create(librarian, bookInput(isbn = "978-0-306-40615-7")), id, archived = false)
            assertIsbnConflict(client.edit("$books/$otherId", librarian, """{"isbn":"0-306-40615-2"}"""), id, archived = false)
            client.create(librarian, bookInput(isbn = "0-306-40615-3")).error(HttpStatusCode.BadRequest, "INVALID_DATA")
            client.create(librarian, bookInput(isbn = "9780306406158")).error(HttpStatusCode.BadRequest, "INVALID_DATA")
            for (invalid in listOf("{}", "[]", """{"title":null}""", """{"unknown":1}""", """{"totalCopies":"4"}""", """{"authors":[null]}""")) {
                client.edit(path, librarian, invalid).error(HttpStatusCode.BadRequest, "INVALID_DATA")
            }
            client.edit(path, librarian, "{}", ContentType.Text.Plain)
                .error(HttpStatusCode.UnsupportedMediaType, "UNSUPPORTED_MEDIA_TYPE")
            client.edit("$books/${UUID.randomUUID()}", librarian, """{"publicationYear":0}""")
                .error(HttpStatusCode.BadRequest, "INVALID_DATA")
            for (query in listOf("limit=0", "offset=-1", "archived=yes", "year=2101", "genreId=1-1-1-1-1", "limit=1&limit=2", "sort=other")) {
                client.read("$books?$query", student.token).error(HttpStatusCode.BadRequest, "INVALID_DATA")
            }
            client.read("$books/1-1-1-1-1", student.token).error(HttpStatusCode.BadRequest, "INVALID_DATA")

            val edited = client.edit(path, librarian, """{"title":" Новое имя ","series":null,"description":"   ","isbn":"978-0-306-40615-7"}""")
                .json(HttpStatusCode.OK)
            assertEquals("Новое имя", edited.text("title"))
            assertEquals(JsonNull, edited["series"])
            assertEquals(JsonNull, edited["description"])
            assertEquals(first["isbn"], edited["isbn"])
            for (field in listOf("authors", "genres", "publisher", "publicationYear", "totalCopies")) {
                assertEquals(first[field], edited[field], field)
            }
            val replaced = client.edit("$books/$otherId", librarian, """{"authors":[" Новый автор "],"genres":[" детектив "],"isbn":null}""")
                .json(HttpStatusCode.OK)
            assertEquals(listOf("Новый автор"), replaced.strings("authors"))
            assertEquals(listOf("Детектив"), replaced.strings("genres"))
            assertEquals(JsonNull, replaced["isbn"])

            client.create(student.token, bookInput()).error(HttpStatusCode.Forbidden, "FORBIDDEN")
            client.edit(path, student.token, """{"title":"Forbidden"}""").error(HttpStatusCode.Forbidden, "FORBIDDEN")
            client.delete(path) { bearerAuth(student.token) }.error(HttpStatusCode.Forbidden, "FORBIDDEN")
            client.post("$path/restore") { bearerAuth(student.token) }.error(HttpStatusCode.Forbidden, "FORBIDDEN")
            repeat(2) { assertEquals(HttpStatusCode.NoContent, client.delete(path) { bearerAuth(librarian) }.status) }
            client.read("$books?archived=true", student.token).error(HttpStatusCode.Forbidden, "FORBIDDEN")
            client.read(path, student.token).error(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
            assertFalse(id in ids(client.read(books, student.token).json(HttpStatusCode.OK)))
            client.edit(path, librarian, """{"title":"Archived"}""").error(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
            assertEquals(listOf(id), ids(client.read("$books?archived=true", librarian).json(HttpStatusCode.OK)))
            assertEquals(listOf("Детектив", "Приключения"), client.read(genres, student.token).json(HttpStatusCode.OK).items().map { it.text("name") })
            val archived = client.read(path, librarian).json(HttpStatusCode.OK)
            assertNotEquals(JsonNull, archived["archivedAt"])
            assertEquals(false, archived.getValue("acceptingReservations").jsonPrimitive.boolean)
            assertIsbnConflict(client.create(librarian, bookInput()), id, archived = true)
            val restored = client.post("$path/restore") { bearerAuth(librarian) }.json(HttpStatusCode.OK)
            assertEquals(id, restored.text("id"))
            assertEquals(archived["isbn"], restored["isbn"])
            assertEquals(JsonNull, restored["archivedAt"])
            assertEquals(false, restored.getValue("acceptingReservations").jsonPrimitive.boolean)
            assertEquals(restored, client.post("$path/restore") { bearerAuth(librarian) }.json(HttpStatusCode.OK))
            assertEquals(restored, client.read(path, student.token).json(HttpStatusCode.OK))
        }
    }

    @Test
    fun ratingSortUsesRawAveragesBeforePagingAndKeepsUnratedBooksLast() = withCatalog { db, auth, _ ->
        val librarian = auth.login("librarian", "password").token
        val reviewers = List(8) { auth.register(registration("reviewer${it + 1}")).user.id }
        val bookIds = List(6) { UUID(0, it.toLong() + 1) }
        val bookGenres = listOf(
            listOf("Детектив"), listOf("Детектив"), listOf("Детектив", "Фантастика"),
            listOf("Фантастика"), listOf("Фантастика"), listOf("Приключения"),
        )
        val bookRatings = listOf(
            emptyList(), listOf(4, 4, 4, 5), listOf(4, 4, 4, 4, 4, 5, 5),
            listOf(4, 4, 4, 4, 4, 4, 5, 5), emptyList(), listOf(5),
        )
        val repository = PostgresBookRepository(db.database)
        val reviews = PostgresReviewRepository()
        val now = clock.instant()
        repository.transaction {
            for ((index, id) in bookIds.withIndex()) {
                val fields = BookFields(
                    title = "Книга ${index + 1}", authors = listOf("Автор"), genres = bookGenres[index],
                    publisher = "Издательство", publicationYear = 2020, totalCopies = 1,
                    acceptingReservations = true, series = null, description = null, isbn = null,
                )
                repository.insert(Book(id, fields, now, now))
                for ((reviewer, rating) in reviewers.zip(bookRatings[index])) {
                    reviews.insert(reviewer, id, rating, "Рецензия", now)
                }
            }
        }

        testApplication {
            application { configureServer(auth, books = bookService(repository)) }
            fun assertOrder(page: JsonObject, vararg indices: Int) {
                assertEquals(indices.map { bookIds[it].toString() }, page.items().map { it.text("id") })
            }

            for (query in listOf("", "?sort=default")) {
                assertOrder(client.read("$books$query", librarian).json(HttpStatusCode.OK), 0, 1, 2, 3, 4, 5)
            }
            val ascending = client.read("$books?sort=rating_asc", librarian).json(HttpStatusCode.OK)
            val descending = client.read("$books?sort=rating_desc", librarian).json(HttpStatusCode.OK)
            assertOrder(ascending, 1, 3, 2, 5, 0, 4)
            assertOrder(descending, 5, 2, 1, 3, 0, 4)

            val displayedAverages = listOf(JsonNull, JsonPrimitive(4.3), JsonPrimitive(4.3), JsonPrimitive(4.3), JsonNull, JsonPrimitive(5.0))
            for (page in listOf(ascending, descending)) {
                assertEquals(6, page.int("total"))
                val itemsById = page.items().associateBy { it.text("id") }
                for ((index, id) in bookIds.withIndex()) {
                    val book = itemsById.getValue(id.toString())
                    assertEquals(displayedAverages[index], book["averageRating"], "book $id")
                    assertEquals(bookRatings[index].size, book.int("reviewCount"), "book $id")
                }
            }

            val selectedGenres = client.read(genres, librarian).json(HttpStatusCode.OK).items()
                .filter { it.text("name") in listOf("Детектив", "Фантастика") }
                .joinToString("&") { "genreId=${it.text("id")}" }
            for ((sort, firstPage, secondPage) in listOf(
                Triple("rating_asc", intArrayOf(1, 3), intArrayOf(2, 0)),
                Triple("rating_desc", intArrayOf(2, 1), intArrayOf(3, 0)),
            )) {
                val url = "$books?$selectedGenres&sort=$sort&limit=2"
                val first = client.read(url, librarian).json(HttpStatusCode.OK)
                val second = client.read("$url&offset=2", librarian).json(HttpStatusCode.OK)
                assertOrder(first, *firstPage)
                assertOrder(second, *secondPage)
                assertEquals(5, first.int("total"))
                assertEquals(5, second.int("total"))
                assertEquals(2, second.int("offset"))
            }
        }
    }

    @Test
    fun equivalentIsbnsCannotBeCreatedConcurrently() = withCatalog { db, auth, _ ->
        val librarian = auth.login("librarian", "password").token
        testApplication {
            val repository = PostgresBookRepository(db.database)
            application { configureServer(auth, books = bookService(repository)) }
            val results = coroutineScope {
                listOf("0-306-40615-2", "9780306406157").map { isbn ->
                    async { client.create(librarian, bookInput(isbn = isbn)) }
                }.awaitAll()
            }
            val created = results.single { it.status == HttpStatusCode.Created }.json(HttpStatusCode.Created)
            assertIsbnConflict(results.single { it.status != HttpStatusCode.Created }, created.text("id"), archived = false)
            assertEquals(1, client.read(books, librarian).json(HttpStatusCode.OK).int("total"))
        }
    }

    @Test
    fun coverUploadReadAndReplacement() = withCatalog { db, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val pending = auth.register(registration("pending"))
        val student = auth.register(registration("student"))
        students.decide(student.user.id, StudentApprovalDecision.APPROVE)
        val origin = "https://covers.example.test:8443"
        val repository = PostgresBookRepository(db.database)
        val encoder = WebpBookCoverEncoder()
        val covers = BookCoverService(repository, FileBookCoverStorage(coverDirectory), encoder, clock)

        testApplication {
            application {
                configureServer(auth, books = bookService(repository),
                    covers = covers, publicOrigin = origin)
            }
            val id = client.create(librarian, bookInput()).json(HttpStatusCode.Created).text("id")
            val path = "$books/$id"
            val png = image("png", 2000, 1500)
            val jpeg = image("jpeg", 20, 30)

            client.uploadCover("$path/cover", null, png).error(HttpStatusCode.Unauthorized, "INVALID_SESSION")
            client.uploadCover("$path/cover", pending.token, png).error(HttpStatusCode.Forbidden, "FORBIDDEN")
            client.uploadCover("$path/cover", student.token, png).error(HttpStatusCode.Forbidden, "FORBIDDEN")
            transaction(db.database) { exec("UPDATE users SET status = 'PENDING' WHERE role = 'LIBRARIAN'") }
            client.uploadCover("$path/cover", librarian, png).error(HttpStatusCode.Forbidden, "ACCOUNT_NOT_APPROVED")
            transaction(db.database) { exec("UPDATE users SET status = 'ACTIVE' WHERE role = 'LIBRARIAN'") }
            client.uploadCover("$books/${UUID.randomUUID()}/cover", librarian, png)
                .error(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")

            val uploaded = client.uploadCover("$path/cover", librarian, png)
            assertEquals(HttpStatusCode.NoContent, uploaded.status, uploaded.bodyAsText())
            assertEquals("", uploaded.bodyAsText())
            val firstUrl = client.read(path, student.token).json(HttpStatusCode.OK).text("coverUrl")
            assertTrue(firstUrl.startsWith("$origin/media/covers/"))
            val firstPath = URI(firstUrl).path
            assertEquals(firstUrl, client.read(books, student.token).json(HttpStatusCode.OK).items().single().text("coverUrl"))
            val firstBytes = client.get(firstPath).webp()
            val decoded = ImageIO.read(firstBytes.inputStream())
            assertEquals(1200, decoded.width)
            assertEquals(900, decoded.height)

            assertEquals(HttpStatusCode.NoContent, client.uploadCover("$path/cover", librarian, jpeg).status)
            val secondUrl = client.read(path, librarian).json(HttpStatusCode.OK).text("coverUrl")
            assertNotEquals(firstUrl, secondUrl)
            client.get(firstPath).error(HttpStatusCode.NotFound, "COVER_NOT_FOUND")
            val secondPath = URI(secondUrl).path
            val secondBytes = client.get(secondPath).webp()
            assertEquals(30, ImageIO.read(secondBytes.inputStream()).height)
            assertEquals(HttpStatusCode.NoContent, client.uploadCover("$path/cover", librarian, secondBytes).status)
            val thirdUrl = client.read(path, librarian).json(HttpStatusCode.OK).text("coverUrl")
            assertNotEquals(secondUrl, thirdUrl)
            val thirdPath = URI(thirdUrl).path
            val thirdBytes = client.get(thirdPath).webp()
            val thirdKey = thirdPath.substringAfterLast('/')

            client.uploadCover("$path/cover", librarian, jpeg, extra = true).error(HttpStatusCode.BadRequest, "INVALID_DATA")
            client.uploadCover("$path/cover", librarian, jpeg, name = "image").error(HttpStatusCode.BadRequest, "INVALID_DATA")
            client.uploadCover("$path/cover", librarian, null).error(HttpStatusCode.BadRequest, "INVALID_DATA")
            client.uploadCover("$path/cover", librarian, "GIF89a".encodeToByteArray())
                .error(HttpStatusCode.UnsupportedMediaType, "UNSUPPORTED_MEDIA_TYPE")
            client.uploadCover("$path/cover", librarian, png.copyOf(png.size - 12))
                .error(HttpStatusCode.BadRequest, "INVALID_IMAGE")
            client.uploadCover("$path/cover", librarian, jpeg.copyOf(jpeg.size - 2))
                .error(HttpStatusCode.BadRequest, "INVALID_IMAGE")
            client.uploadCover("$path/cover", librarian, secondBytes.copyOf(secondBytes.size - 2))
                .error(HttpStatusCode.BadRequest, "INVALID_IMAGE")
            client.uploadCover("$path/cover", librarian, ByteArray(MAX_COVER_BYTES + 1))
                .error(HttpStatusCode.PayloadTooLarge, "PAYLOAD_TOO_LARGE")
            val streamed = client.post("$path/cover") {
                bearerAuth(librarian)
                setBody(MultiPartFormDataContent(formData {
                    append("file", ChannelProvider { ByteReadChannel(ByteArray(MAX_COVER_BYTES + 128 * 1024)) }, coverPartHeaders)
                }))
            }
            streamed.error(HttpStatusCode.PayloadTooLarge, "PAYLOAD_TOO_LARGE")
            client.uploadCover("$path/cover", librarian, image("png", 5001, 4000))
                .error(HttpStatusCode.BadRequest, "INVALID_IMAGE")

            // Имитируем сбой записи ссылки в БД после успешного кодирования и сохранения файла.
            transaction(db.database) {
                exec("ALTER TABLE books ADD CONSTRAINT reject_cover_replacement CHECK (cover_path = '$thirdKey')")
            }
            client.uploadCover("$path/cover", librarian, png).error(HttpStatusCode.InternalServerError, "INTERNAL_ERROR")
            assertEquals(thirdUrl, client.read(path, librarian).json(HttpStatusCode.OK).text("coverUrl"))
            assertContentEquals(thirdBytes, client.get(thirdPath).webp())
            assertEquals(listOf(thirdKey), Files.list(coverDirectory).use { it.map { file -> file.fileName.toString() }.toList() })

            assertEquals(HttpStatusCode.NoContent, client.delete(path) { bearerAuth(librarian) }.status)
            client.uploadCover("$path/cover", librarian, png).error(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
            assertEquals(thirdUrl, client.read(path, librarian).json(HttpStatusCode.OK).text("coverUrl"))
            assertContentEquals(thirdBytes, client.get(thirdPath).webp())
            client.get("/media/covers/${UUID.randomUUID()}.webp").error(HttpStatusCode.NotFound, "COVER_NOT_FOUND")
            client.get("/media/covers/invalid.webp").error(HttpStatusCode.NotFound, "COVER_NOT_FOUND")
        }
    }

    private suspend fun HttpClient.uploadCover(
        path: String, token: String?, image: ByteArray?, extra: Boolean = false, name: String = "file",
    ) = post(path) {
        token?.let { bearerAuth(it) }
        setBody(MultiPartFormDataContent(formData {
            if (image != null) append(name, image, coverPartHeaders)
            if (extra) append("caption", "unexpected")
        }))
    }

    private val coverPartHeaders = Headers.build {
        append(HttpHeaders.ContentDisposition, "filename=client.gif")
        append(HttpHeaders.ContentType, "image/gif")
    }

    private suspend fun HttpResponse.webp(): ByteArray {
        assertEquals(HttpStatusCode.OK, status)
        assertEquals("image/webp", headers[HttpHeaders.ContentType])
        val bytes = readRawBytes()
        assertEquals("RIFF", bytes.decodeToString(0, 4))
        assertEquals("WEBP", bytes.decodeToString(8, 12))
        return bytes
    }

    private fun image(format: String, width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY)
        val bytes = ByteArrayOutputStream()
        assertTrue(ImageIO.write(image, format, bytes))
        return bytes.toByteArray()
    }

    private fun withCatalog(block: suspend (DatabaseConnection, AuthService, StudentService) -> Unit) = runBlocking {
        PostgreSQLContainer("postgres:17").use { postgres ->
            postgres.start()
            val config = DatabaseConfig(postgres.host, postgres.firstMappedPort, postgres.databaseName, postgres.username, postgres.password)
            DatabaseConnection.open(config).use { db ->
                val repo = PostgresAuthRepository(db.database)
                val passwords = BCryptPasswordHasher()
                val created = CreateLibrarian(repo, passwords, clock).execute("librarian", "Library", "User", null, "password")
                assertEquals(CreateLibrarianResult.CREATED, created)
                block(db, AuthService(repo, passwords, SecureTokens(), clock), StudentService(repo, clock))
            }
        }
    }

    private fun bookService(books: PostgresBookRepository): BookService {
        val favorites = PostgresFavoriteRepository(books)
        val reviews = PostgresReviewRepository()
        return BookService(books, favorites, clock, PostgresReservationRepository(favorites, reviews), reviews)
    }

    private fun registration(login: String) = Registration(login, "password", "Иванов", "Иван", null, 5, "А")

    private fun bookInput(
        title: String = " 100%_ книга ",
        genres: String = """[" Фантастика ","Детектив","фантастика"]""",
        isbn: String = " 0-306-40615-2 ",
        publisher: String = " Книжный дом ",
    ) = """
        {"title":"$title","authors":[" Анна Смирнова ","Борис Петров","АННА СМИРНОВА"],"genres":$genres,
        "publisher":"$publisher","publicationYear":2020,"totalCopies":4,"acceptingReservations":true,
        "series":" Серия ","description":" Аннотация ","isbn":"$isbn"}
    """.trimIndent()

    private suspend fun HttpClient.create(token: String, body: String) = post(books) {
        bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.edit(path: String, token: String, body: String, type: ContentType = ContentType.Application.Json) =
        patch(path) {
            bearerAuth(token)
            contentType(type)
            setBody(body)
        }

    private suspend fun HttpClient.read(path: String, token: String) = get(path) { bearerAuth(token) }

    private suspend fun HttpResponse.json(expectedStatus: HttpStatusCode): JsonObject {
        val body = bodyAsText()
        assertEquals(expectedStatus, status, body)
        return Json.parseToJsonElement(body).jsonObject
    }

    private suspend fun HttpResponse.error(status: HttpStatusCode, code: String): JsonObject {
        val error = json(status).getValue("error").jsonObject
        assertEquals(code, error.text("code"))
        return error.getValue("details").jsonObject
    }

    private suspend fun assertIsbnConflict(response: HttpResponse, id: String, archived: Boolean) {
        val details = response.error(HttpStatusCode.Conflict, "ISBN_ALREADY_EXISTS")
        assertEquals(JsonPrimitive(id), details["bookId"])
        assertEquals(JsonPrimitive(archived), details["archived"])
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int
    private fun JsonObject.strings(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }
    private fun JsonObject.items() = getValue("items").jsonArray.map { it.jsonObject }
}
