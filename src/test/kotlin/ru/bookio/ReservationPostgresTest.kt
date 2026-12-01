package ru.bookio

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.testcontainers.postgresql.PostgreSQLContainer
import ru.bookio.application.auth.AuthService
import ru.bookio.application.auth.CreateLibrarian
import ru.bookio.application.auth.CreateLibrarianResult
import ru.bookio.application.books.BookService
import ru.bookio.application.reservations.ReservationService
import ru.bookio.application.students.StudentApprovalDecision
import ru.bookio.application.students.StudentService
import ru.bookio.bootstrap.configureServer
import ru.bookio.domain.model.Registration
import ru.bookio.infrastructure.database.*
import ru.bookio.infrastructure.security.BCryptPasswordHasher
import ru.bookio.infrastructure.security.SecureTokens

class ReservationPostgresTest {
    private val clock = Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC)
    private val books = "/api/v1/books"
    private val reservations = "/api/v1/reservations"

    @Test
    fun rolesOwnershipSchemasAndPagination() = withServer { _, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = auth.register(registration("alice"))
        val bob = auth.register(registration("bob"))
        val pending = auth.register(registration("pending"))
        students.decide(alice.user.id, StudentApprovalDecision.APPROVE)
        students.decide(bob.user.id, StudentApprovalDecision.APPROVE)
        val firstBook = client.createBook(librarian)
        val secondBook = client.createBook(librarian)

        client.get(reservations).assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
        client.reserve(pending.token, firstBook).assertError(HttpStatusCode.Forbidden, "ACCOUNT_NOT_APPROVED")
        client.reserve(librarian, firstBook).assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
        client.read(reservations, alice.token).assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
        client.read("$reservations/my", librarian).assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
        client.reserve(alice.token, firstBook, 7).assertError(HttpStatusCode.BadRequest, "INVALID_DURATION")
        client.reserve(alice.token, "1-1-1-1-1").assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        client.read("$reservations/my?group=all", alice.token).assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        client.read("$reservations?status=processing", librarian).assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        client.read("$reservations/my?limit=0", alice.token).assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        client.read("$reservations?offset=-1", librarian).assertError(HttpStatusCode.BadRequest, "INVALID_DATA")

        val first = client.reserve(alice.token, firstBook).json(HttpStatusCode.Created)
        val second = client.reserve(alice.token, secondBook, 28).json(HttpStatusCode.Created)
        val id = first.text("id")
        assertEquals(firstBook, first.text("bookId"))
        assertEquals("PROCESSING", first.text("status"))
        assertEquals(14, first.int("requestedDurationDays"))
        assertEquals(28, second.int("requestedDurationDays"))
        for (field in listOf(
            "approvedDurationDays", "approvedAt", "pickupDeadlineAt", "issuedAt", "dueAt", "closedAt",
            "closeReason", "rejectionReason",
        )) assertEquals(JsonNull, first[field], field)
        assertEquals(JsonPrimitive(false), first["isFavorite"])
        assertEquals(JsonPrimitive(false), first["hasMyReview"])
        assertFalse("student" in first)
        assertEquals(firstBook, first.getValue("book").jsonObject.text("id"))
        assertEquals(first, client.read("$reservations/$id", alice.token).json(HttpStatusCode.OK))
        client.read("$reservations/$id", bob.token).assertError(HttpStatusCode.NotFound, "RESERVATION_NOT_FOUND")
        client.read("$reservations/${UUID.randomUUID()}", alice.token)
            .assertError(HttpStatusCode.NotFound, "RESERVATION_NOT_FOUND")

        val managed = client.read("$reservations/$id", librarian).json(HttpStatusCode.OK)
        val student = managed.getValue("student").jsonObject
        assertEquals(alice.user.id.toString(), student.text("id"))
        assertEquals("Иванов", student.text("lastName"))
        assertEquals(5, student.int("grade"))
        assertFalse("isFavorite" in managed)
        assertFalse("hasMyReview" in managed)
        assertEquals(first.getValue("book"), managed["book"])

        val ordered = listOf(id, second.text("id")).sorted()
        for ((path, token) in listOf("$reservations/my" to alice.token, reservations to librarian)) {
            val full = client.read(path, token).json(HttpStatusCode.OK)
            assertEquals(ordered, full.ids())
            assertEquals(2, full.int("total"))
            assertEquals(20, full.int("limit"))
            for (offset in ordered.indices) {
                val page = client.read("$path?limit=1&offset=$offset", token).json(HttpStatusCode.OK)
                assertEquals(listOf(ordered[offset]), page.ids())
                assertEquals(2, page.int("total"))
                assertEquals(offset, page.int("offset"))
            }
        }
        assertEquals(ordered, client.read("$reservations?status=PROCESSING", librarian).json(HttpStatusCode.OK).ids())
        assertEquals(emptyList(), client.read("$reservations?status=APPROVED", librarian).json(HttpStatusCode.OK).ids())
        assertEquals(emptyList(), client.read("$reservations/my?group=completed", alice.token).json(HttpStatusCode.OK).ids())
        assertEquals(emptyList(), client.read("$reservations/my", bob.token).json(HttpStatusCode.OK).ids())

        client.patch("$books/$firstBook") {
            bearerAuth(librarian)
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Updated","acceptingReservations":false}""")
        }.json(HttpStatusCode.OK)
        assertEquals("Updated", client.read("$reservations/$id", alice.token).json(HttpStatusCode.OK)
            .getValue("book").jsonObject.text("title"))
        client.reserve(alice.token, firstBook).assertError(HttpStatusCode.Conflict, "ACTIVE_RESERVATION_EXISTS")
        client.reserve(bob.token, firstBook).assertError(HttpStatusCode.Conflict, "BOOK_NOT_ACCEPTING_RESERVATIONS")
    }

    @Test
    fun concurrentReservationsForLastCopyAndDuplicate() = withServer { config, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val bob = activeToken(auth, students, "bob")

        val lastCopy = client.createBook(librarian)
        val (first, second) = race(config, lastCopy, { client.reserve(alice, lastCopy) }, { client.reserve(bob, lastCopy) })
        val responses = listOf(first, second)
        responses.single { it.status == HttpStatusCode.Created }.json(HttpStatusCode.Created)
        responses.single { it.status == HttpStatusCode.Conflict }.assertError(HttpStatusCode.Conflict, "NO_AVAILABLE_COPIES")
        val catalog = client.read(books, alice).json(HttpStatusCode.OK)
        assertStock(catalog.getValue("items").jsonArray.single().jsonObject, reserved = 1, available = 0)
        assertStock(client.read("$books/$lastCopy", alice).json(HttpStatusCode.OK), reserved = 1, available = 0)

        val duplicateBook = client.createBook(librarian, copies = 2)
        val (left, right) = race(config, duplicateBook, { client.reserve(alice, duplicateBook) }, {
            client.reserve(alice, duplicateBook)
        })
        val duplicates = listOf(left, right)
        duplicates.single { it.status == HttpStatusCode.Created }.json(HttpStatusCode.Created)
        duplicates.single { it.status == HttpStatusCode.Conflict }
            .assertError(HttpStatusCode.Conflict, "ACTIVE_RESERVATION_EXISTS")
        assertStock(client.read("$books/$duplicateBook", alice).json(HttpStatusCode.OK), reserved = 1, available = 1)
    }

    @Test
    fun concurrentReservationWithStockReductionAndArchive() = withServer { config, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val student = activeToken(auth, students, "alice")
        val stock = client.createBook(librarian)
        val (reserved, reduced) = race(config, stock, { client.reserve(student, stock) }, {
            client.patch("$books/$stock") {
                bearerAuth(librarian)
                contentType(ContentType.Application.Json)
                setBody("""{"totalCopies":0}""")
            }
        })
        if (reserved.status == HttpStatusCode.Created) {
            reduced.assertError(HttpStatusCode.Conflict, "STOCK_BELOW_COMMITTED")
            assertStock(client.read("$books/$stock", student).json(HttpStatusCode.OK), reserved = 1, available = 0)
        } else {
            reserved.assertError(HttpStatusCode.Conflict, "NO_AVAILABLE_COPIES")
            assertStock(reduced.json(HttpStatusCode.OK), reserved = 0, available = 0)
        }

        val archive = client.createBook(librarian)
        val (created, archived) = race(config, archive, { client.reserve(student, archive) }, {
            client.delete("$books/$archive") { bearerAuth(librarian) }
        })
        if (created.status == HttpStatusCode.Created) {
            archived.assertError(HttpStatusCode.Conflict, "BOOK_HAS_ACTIVE_RESERVATIONS")
            assertStock(client.read("$books/$archive", student).json(HttpStatusCode.OK), reserved = 1, available = 0)
        } else {
            created.assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
            assertEquals(HttpStatusCode.NoContent, archived.status)
            client.read("$books/$archive", student).assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        }
    }

    @Test
    fun databaseConstraintsAndEffectiveStatuses() = withServer { config, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = auth.register(registration("alice"))
        students.decide(alice.user.id, StudentApprovalDecision.APPROVE)
        val overdueBook = client.createBook(librarian)
        val pickupBook = client.createBook(librarian, copies = 2)
        val archivedBook = client.createBook(librarian)
        assertEquals(HttpStatusCode.NoContent, client.delete("$books/$archivedBook") { bearerAuth(librarian) }.status)

        val due = clock.instant().atOffset(ZoneOffset.UTC)
        val overdueId = UUID.randomUUID()
        val pickupId = UUID.randomUUID()
        connection(config).use { sql ->
            sql.prepareStatement("""
                INSERT INTO reservations (id, student_id, book_id, status, requested_duration_days,
                    approved_duration_days, created_at, approved_at, pickup_deadline_at, issued_at, due_at)
                VALUES (?, ?, ?, ?, 14, 14, ?, ?, ?, ?, ?)
            """.trimIndent()).use { statement ->
                statement.setObject(1, overdueId)
                statement.setObject(2, alice.user.id)
                statement.setObject(3, UUID.fromString(overdueBook))
                statement.setString(4, "ISSUED")
                statement.setObject(5, due.minusDays(15))
                statement.setObject(6, due.minusDays(15))
                statement.setObject(7, due.minusDays(12))
                statement.setObject(8, due.minusDays(14))
                statement.setObject(9, due)
                assertEquals(1, statement.executeUpdate())

                statement.setObject(1, pickupId)
                statement.setObject(3, UUID.fromString(pickupBook))
                statement.setString(4, "APPROVED")
                statement.setObject(5, due.minusDays(3))
                statement.setObject(6, due.minusDays(3))
                statement.setObject(7, due)
                statement.setObject(8, null)
                statement.setObject(9, null)
                assertEquals(1, statement.executeUpdate())
            }
            sql.prepareStatement("""
                INSERT INTO reservations (id, student_id, book_id, status, requested_duration_days, created_at)
                VALUES (?, ?, ?, 'PROCESSING', 14, ?)
            """.trimIndent()).use { duplicate ->
                duplicate.setObject(1, UUID.randomUUID())
                duplicate.setObject(2, alice.user.id)
                duplicate.setObject(3, UUID.fromString(pickupBook))
                duplicate.setObject(4, due)
                assertEquals("23505", assertFailsWith<SQLException> { duplicate.executeUpdate() }.sqlState)
            }
        }

        val issued = client.read("$reservations?status=OVERDUE", librarian).json(HttpStatusCode.OK)
        assertEquals(listOf(overdueId.toString()), issued.ids())
        val history = client.read("$reservations/my?group=completed", alice.token).json(HttpStatusCode.OK)
        val expired = history.getValue("items").jsonArray.single().jsonObject
        assertEquals(pickupId.toString(), expired.text("id"))
        assertEquals("COMPLETED", expired.text("status"))
        assertEquals("PICKUP_EXPIRED", expired.text("closeReason"))
        assertEquals(clock.instant().toString(), expired.text("closedAt"))
        val free = client.read("$books/$pickupBook", alice.token).json(HttpStatusCode.OK)
        assertStock(free, reserved = 0, available = 2)
        val borrowed = client.read("$books/$overdueBook", alice.token).json(HttpStatusCode.OK)
        assertEquals(1, borrowed.int("borrowedCopies"))
        assertEquals(0, borrowed.int("availableCopies"))

        client.reserve(alice.token, archivedBook).assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        client.reserve(alice.token, overdueBook).assertError(HttpStatusCode.Conflict, "OVERDUE_BLOCK")
        client.reserve(alice.token, pickupBook).assertError(HttpStatusCode.Conflict, "OVERDUE_BLOCK")
        connection(config).use { sql ->
            sql.prepareStatement("SELECT status FROM reservations WHERE id = ?").use { statement ->
                statement.setObject(1, pickupId)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("COMPLETED", rows.getString("status"))
                }
            }
        }
        assertEquals(HttpStatusCode.NoContent, client.delete("$books/$pickupBook") { bearerAuth(librarian) }.status)
        val historicalBook = client.read("$reservations/$pickupId", alice.token).json(HttpStatusCode.OK)
            .getValue("book").jsonObject
        assertEquals(JsonPrimitive(true), historicalBook["archived"])
    }

    private suspend fun race(
        config: DatabaseConfig,
        bookId: String,
        first: suspend () -> HttpResponse,
        second: suspend () -> HttpResponse,
    ) = coroutineScope {
        val (left, right) = connection(config).use { lock ->
            lock.autoCommit = false
            lock.prepareStatement("SELECT id FROM books WHERE id = ? FOR UPDATE").use { statement ->
                statement.setObject(1, UUID.fromString(bookId))
                statement.executeQuery().use { assertTrue(it.next()) }
            }
            val left = async { first() }
            val right = async { second() }
            connection(config).use { observer ->
                withTimeout(10_000) {
                    do {
                        val waiting = observer.createStatement().use { statement ->
                            statement.executeQuery("""
                                SELECT count(*) FROM pg_stat_activity
                                WHERE datname = current_database() AND wait_event_type = 'Lock'
                                  AND upper(query) LIKE '%FOR UPDATE%'
                            """.trimIndent()).use { rows ->
                                check(rows.next())
                                rows.getInt(1)
                            }
                        }
                        if (waiting >= 2) break
                        delay(20)
                    } while (true)
                }
            }
            lock.commit()
            left to right
        }
        left.await() to right.await()
    }

    private fun connection(config: DatabaseConfig) =
        DriverManager.getConnection("jdbc:postgresql://${config.host}:${config.port}/${config.name}", config.user, config.password)

    private fun withServer(block: suspend ApplicationTestBuilder.(DatabaseConfig, AuthService, StudentService) -> Unit) {
        PostgreSQLContainer("postgres:17").use { postgres ->
            postgres.start()
            val config = DatabaseConfig(postgres.host, postgres.firstMappedPort, postgres.databaseName, postgres.username, postgres.password)
            DatabaseConnection.open(config).use { db ->
                val repository = PostgresAuthRepository(db.database)
                val passwords = BCryptPasswordHasher()
                val create = CreateLibrarian(repository, passwords, clock)
                assertEquals(CreateLibrarianResult.CREATED, create.execute("librarian", "Library", "User", null, "password"))
                val auth = AuthService(repository, passwords, SecureTokens(), clock)
                val students = StudentService(repository, clock)
                val bookRepository = PostgresBookRepository(db.database)
                testApplication {
                    application {
                        configureServer(auth, books = BookService(bookRepository, clock),
                            reservations = ReservationService(bookRepository, PostgresReservationRepository(), clock))
                    }
                    startApplication()
                    block(config, auth, students)
                }
            }
        }
    }

    private suspend fun activeToken(auth: AuthService, students: StudentService, login: String): String {
        val session = auth.register(registration(login))
        students.decide(session.user.id, StudentApprovalDecision.APPROVE)
        return session.token
    }

    private fun registration(login: String) = Registration(login, "password", "Иванов", "Иван", null, 5, "А")

    private suspend fun HttpClient.createBook(token: String, copies: Int = 1): String =
        post(books) {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Book","authors":["Author"],"genres":["Genre"],"publisher":"Press","publicationYear":2025,
                "totalCopies":$copies,"acceptingReservations":true}""")
        }.json(HttpStatusCode.Created).text("id")

    private suspend fun HttpClient.reserve(token: String, book: String, days: Int = 14) = post(reservations) {
        bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody("""{"bookId":"$book","requestedDurationDays":$days}""")
    }

    private suspend fun HttpClient.read(path: String, token: String) = get(path) { bearerAuth(token) }

    private suspend fun HttpResponse.json(expectedStatus: HttpStatusCode): JsonObject {
        val body = bodyAsText()
        assertEquals(expectedStatus, status, body)
        return Json.parseToJsonElement(body).jsonObject
    }

    private suspend fun HttpResponse.assertError(expectedStatus: HttpStatusCode, code: String) {
        assertEquals(code, json(expectedStatus).getValue("error").jsonObject.text("code"))
    }

    private fun assertStock(book: JsonObject, reserved: Int, available: Int) {
        assertEquals(reserved, book.int("reservedCopies"))
        assertEquals(0, book.int("borrowedCopies"))
        assertEquals(available, book.int("availableCopies"))
        assertEquals(reserved + available, book.int("totalCopies"))
    }

    private fun JsonObject.ids() = getValue("items").jsonArray.map { it.jsonObject.text("id") }
    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private fun JsonObject.int(name: String) = getValue(name).jsonPrimitive.int
}
