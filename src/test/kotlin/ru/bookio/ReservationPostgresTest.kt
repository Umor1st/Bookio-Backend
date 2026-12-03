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
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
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
import ru.bookio.application.favorites.FavoriteService
import ru.bookio.application.reservations.ReservationService
import ru.bookio.application.students.StudentApprovalDecision
import ru.bookio.application.students.StudentService
import ru.bookio.bootstrap.configureServer
import ru.bookio.domain.model.Registration
import ru.bookio.infrastructure.database.*
import ru.bookio.infrastructure.security.BCryptPasswordHasher
import ru.bookio.infrastructure.security.SecureTokens

class ReservationPostgresTest {
    private val clock = object : Clock() {
        @Volatile var now: Instant = Instant.parse("2026-01-01T12:00:00Z")
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = fixed(now, zone)
    }
    private val books = "/api/v1/books"
    private val reservations = "/api/v1/reservations"
    private val favorites = "/api/v1/favorites"

    @Test
    fun favoriteLifecyclePreservesStudentHistoryAndIsolation() = withServer { _, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val bob = activeToken(auth, students, "bob")
        val pending = auth.register(registration("pending")).token
        val book = client.createBook(librarian)
        val bookPath = "$books/$book"
        val favoritePath = "$favorites/$book"

        client.get(favorites).assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
        client.read(favorites, librarian).assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
        client.put(favoritePath) { bearerAuth(pending) }.assertError(HttpStatusCode.Forbidden, "ACCOUNT_NOT_APPROVED")
        client.delete(favoritePath) { bearerAuth(librarian) }.assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
        client.read("$favorites?limit=0", alice).assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        val unknownPath = "$favorites/${UUID.randomUUID()}"
        client.put(unknownPath) { bearerAuth(alice) }.assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        client.delete(unknownPath) { bearerAuth(alice) }.assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        client.put("$favorites/invalid") { bearerAuth(alice) }.assertError(HttpStatusCode.BadRequest, "INVALID_DATA")

        repeat(2) { client.put(favoritePath) { bearerAuth(alice) }.assertNoContent() }
        client.delete(favoritePath) { bearerAuth(bob) }.assertNoContent()
        assertEquals(listOf(book), client.read(favorites, alice).json(HttpStatusCode.OK).ids())
        assertTrue(client.read(favorites, bob).json(HttpStatusCode.OK).ids().isEmpty())
        assertEquals(JsonPrimitive(true), client.read(bookPath, alice).json(HttpStatusCode.OK)["isFavorite"])
        for (token in listOf(bob, librarian)) {
            assertEquals(JsonPrimitive(false), client.read(bookPath, token).json(HttpStatusCode.OK)["isFavorite"])
        }
        client.put(favoritePath) { bearerAuth(bob) }.assertNoContent()

        val created = client.reserve(alice, book).json(HttpStatusCode.Created)
        val reservationId = created.text("id")
        val reservationPath = "$reservations/$reservationId"
        assertEquals(JsonPrimitive(true), created["isFavorite"])
        assertEquals(JsonPrimitive(true), client.read("$reservations/my", alice).json(HttpStatusCode.OK)
            .getValue("items").jsonArray.single().jsonObject["isFavorite"])
        assertEquals(JsonPrimitive(true), client.post("$reservationPath/cancel") { bearerAuth(alice) }
            .json(HttpStatusCode.OK)["isFavorite"])
        assertFalse("isFavorite" in client.read(reservationPath, librarian).json(HttpStatusCode.OK))

        client.delete(bookPath) { bearerAuth(librarian) }.assertNoContent()
        client.read(bookPath, alice).assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        for (token in listOf(alice, bob)) {
            val hidden = client.read(favorites, token).json(HttpStatusCode.OK)
            assertTrue(hidden.ids().isEmpty())
            assertEquals(0, hidden.int("total"))
        }
        val history = client.read("$reservations/my?group=completed", alice).json(HttpStatusCode.OK)
            .getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), history.getValue("book").jsonObject["archived"])
        assertEquals(JsonPrimitive(true), history["isFavorite"])
        assertEquals(JsonPrimitive(true), client.read(reservationPath, alice).json(HttpStatusCode.OK)["isFavorite"])
        client.put(favoritePath) { bearerAuth(alice) }.assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        repeat(2) { client.delete(favoritePath) { bearerAuth(alice) }.assertNoContent() }
        assertEquals(JsonPrimitive(false), client.read(reservationPath, alice).json(HttpStatusCode.OK)["isFavorite"])

        client.post("$bookPath/restore") { bearerAuth(librarian) }.json(HttpStatusCode.OK)
        assertTrue(client.read(favorites, alice).json(HttpStatusCode.OK).ids().isEmpty())
        val restored = client.read(favorites, bob).json(HttpStatusCode.OK).getValue("items").jsonArray.single().jsonObject
        assertEquals(book, restored.text("id"))
        assertEquals(JsonPrimitive(false), restored["acceptingReservations"])
    }

    @Test
    fun favoritePagesSortByBookCreationThenUuid() = withServer { _, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val student = activeToken(auth, students, "student")
        val older = client.createBook(librarian)
        clock.now = clock.now.plusSeconds(1)
        val newer = List(3) { client.createBook(librarian) }.sorted()
        val expected = newer + older
        for (book in expected.reversed()) {
            client.put("$favorites/$book") { bearerAuth(student) }.assertNoContent()
        }
        val full = client.read(favorites, student).json(HttpStatusCode.OK)
        assertEquals(expected, full.ids())
        assertEquals(20, full.int("limit"))
        for (offset in listOf(0, 2, 4)) {
            val page = client.read("$favorites?limit=2&offset=$offset", student).json(HttpStatusCode.OK)
            assertEquals(expected.drop(offset).take(2), page.ids())
            assertEquals(expected.size, page.int("total"))
            assertEquals(2, page.int("limit"))
            assertEquals(offset, page.int("offset"))
        }

        client.delete("$books/${newer.first()}") { bearerAuth(librarian) }.assertNoContent()
        val filtered = client.read("$favorites?limit=2", student).json(HttpStatusCode.OK)
        assertEquals(expected.drop(1).take(2), filtered.ids())
        assertEquals(3, filtered.int("total"))
    }

    @Test
    fun addingFavoriteAndArchivingUseTheSameBookLock() = withServer { config, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val student = activeToken(auth, students, "student")
        val book = client.createBook(librarian)
        val (added, archived) = race(
            config,
            book,
            { client.put("$favorites/$book") { bearerAuth(student) } },
            { client.delete("$books/$book") { bearerAuth(librarian) } },
        )
        archived.assertNoContent()
        val addedBeforeArchive = added.status == HttpStatusCode.NoContent
        if (addedBeforeArchive) added.assertNoContent()
        else added.assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        assertTrue(client.read(favorites, student).json(HttpStatusCode.OK).ids().isEmpty())

        client.post("$books/$book/restore") { bearerAuth(librarian) }.json(HttpStatusCode.OK)
        assertEquals(
            if (addedBeforeArchive) listOf(book) else emptyList(),
            client.read(favorites, student).json(HttpStatusCode.OK).ids(),
        )
    }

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

    @Test
    fun reservationDecisionsEnforceRoleOwnershipAndState() = withServer { _, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val bob = activeToken(auth, students, "bob")
        val book = client.createBook(librarian)
        val id = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
        val approval = """{"approvedDurationDays":28}"""

        client.decision(id, "approve", alice, approval).assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
        client.decision(id, "reject", alice).assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
        client.decision(id, "cancel", bob).assertError(HttpStatusCode.NotFound, "RESERVATION_NOT_FOUND")
        client.decision(UUID.randomUUID().toString(), "approve", librarian, approval)
            .assertError(HttpStatusCode.NotFound, "RESERVATION_NOT_FOUND")
        client.decision(id, "approve", librarian).assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        client.decision(id, "approve", librarian, "{}").assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        client.decision(id, "approve", librarian, """{"approvedDurationDays":21}""")
            .assertError(HttpStatusCode.BadRequest, "INVALID_DURATION")

        val approvedAt = clock.instant()
        val approved = client.decision(id, "approve", librarian, approval).json(HttpStatusCode.OK)
        assertEquals("APPROVED", approved.text("status"))
        assertEquals(14, approved.int("requestedDurationDays"))
        assertEquals(28, approved.int("approvedDurationDays"))
        assertEquals(approvedAt.toString(), approved.text("approvedAt"))
        assertEquals(approvedAt.plusSeconds(72 * 3600).toString(), approved.text("pickupDeadlineAt"))
        assertTrue("student" in approved)
        assertStock(client.read("$books/$book", alice).json(HttpStatusCode.OK), reserved = 1, available = 0)
        client.decision(id, "approve", librarian, approval).assertError(HttpStatusCode.Conflict, "INVALID_RESERVATION_STATE")
        client.decision(id, "reject", librarian).assertError(HttpStatusCode.Conflict, "INVALID_RESERVATION_STATE")

        val cancelled = client.decision(id, "cancel", alice).json(HttpStatusCode.OK)
        assertEquals("COMPLETED", cancelled.text("status"))
        assertEquals("CANCELLED_BY_STUDENT", cancelled.text("closeReason"))
        assertEquals(clock.instant().toString(), cancelled.text("closedAt"))
        assertEquals(approved["pickupDeadlineAt"], cancelled["pickupDeadlineAt"])
        assertFalse("student" in cancelled)
        client.decision(id, "cancel", alice).assertError(HttpStatusCode.Conflict, "INVALID_RESERVATION_STATE")

        val nextId = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
        val librarianCancelled = client.decision(nextId, "cancel", librarian).json(HttpStatusCode.OK)
        assertEquals("COMPLETED", librarianCancelled.text("status"))
        assertEquals("CANCELLED_BY_LIBRARIAN", librarianCancelled.text("closeReason"))
        assertEquals(JsonNull, librarianCancelled["pickupDeadlineAt"])
        assertTrue("student" in librarianCancelled)
        assertStock(client.read("$books/$book", alice).json(HttpStatusCode.OK), reserved = 0, available = 1)
    }

    @Test
    fun rejectionAcceptsOptionalExplanationAndReleasesStock() = withServer { _, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val book = client.createBook(librarian)
        val firstId = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
        val tooLong = "x".repeat(501)
        client.decision(firstId, "reject", librarian, """{"reason":"$tooLong"}""")
            .assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        client.decision(firstId, "reject", librarian, """{"reason":42}""")
            .assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        client.decision(firstId, "reject", librarian, "{").assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        client.decision(firstId, "reject", librarian, "text", ContentType.Text.Plain)
            .assertError(HttpStatusCode.UnsupportedMediaType, "UNSUPPORTED_MEDIA_TYPE")

        val rejected = client.decision(firstId, "reject", librarian, """{"reason":"  Книга повреждена  "}""")
            .json(HttpStatusCode.OK)
        assertEquals("REJECTED", rejected.text("status"))
        assertEquals("Книга повреждена", rejected.text("rejectionReason"))
        assertEquals(clock.instant().toString(), rejected.text("closedAt"))
        assertEquals(JsonNull, rejected["closeReason"])
        assertEquals(rejected["rejectionReason"], client.read("$reservations/$firstId", alice)
            .json(HttpStatusCode.OK)["rejectionReason"])

        for (body in listOf(null, "{}", """{"reason":null}""", """{"reason":"   "}""")) {
            val id = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
            val result = client.decision(id, "reject", librarian, body).json(HttpStatusCode.OK)
            assertEquals("REJECTED", result.text("status"))
            assertEquals(JsonNull, result["rejectionReason"])
            assertStock(client.read("$books/$book", alice).json(HttpStatusCode.OK), reserved = 0, available = 1)
        }
    }

    @Test
    fun exactPickupDeadlineIsAppliedToReadsAndWritesBeforeScheduler() = withServer { config, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val bob = activeToken(auth, students, "bob")
        val fixtures = List(5) {
            val book = client.createBook(librarian)
            val id = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
            client.decision(id, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
            book to id
        }
        val (cancelBook, cancelId) = fixtures[0]
        val (reserveBook, reserveId) = fixtures[1]
        val (stockBook, stockId) = fixtures[2]
        val (archiveBook, archiveId) = fixtures[3]
        val (_, earlyCancelId) = fixtures[4]
        val deadline = clock.instant().plusSeconds(72 * 3600)
        clock.now = deadline.minusNanos(1)
        assertEquals("APPROVED", client.read("$reservations/$cancelId", alice).json(HttpStatusCode.OK).text("status"))
        assertTrue(cancelId in client.read("$reservations?status=APPROVED", librarian).json(HttpStatusCode.OK).ids())
        assertStock(client.read("$books/$cancelBook", alice).json(HttpStatusCode.OK), reserved = 1, available = 0)
        assertEquals("CANCELLED_BY_STUDENT",
            client.decision(earlyCancelId, "cancel", alice).json(HttpStatusCode.OK).text("closeReason"))

        clock.now = deadline
        val effective = client.read("$reservations/$cancelId", alice).json(HttpStatusCode.OK)
        assertEquals("COMPLETED", effective.text("status"))
        assertEquals("PICKUP_EXPIRED", effective.text("closeReason"))
        assertEquals(deadline.toString(), effective.text("closedAt"))
        assertTrue(client.read("$reservations?status=APPROVED", librarian).json(HttpStatusCode.OK).ids().isEmpty())
        assertTrue(cancelId in client.read("$reservations/my?group=completed", alice).json(HttpStatusCode.OK).ids())
        assertStock(client.read("$books/$cancelBook", alice).json(HttpStatusCode.OK), reserved = 0, available = 1)

        client.decision(cancelId, "cancel", bob).assertError(HttpStatusCode.NotFound, "RESERVATION_NOT_FOUND")
        assertStoredStatus(config, cancelId, "APPROVED")
        client.decision(cancelId, "cancel", alice).assertError(HttpStatusCode.Conflict, "PICKUP_EXPIRED")
        assertStoredStatus(config, cancelId, "COMPLETED", deadline)
        client.decision(cancelId, "cancel", librarian).assertError(HttpStatusCode.Conflict, "PICKUP_EXPIRED")

        client.reserve(alice, reserveBook).json(HttpStatusCode.Created)
        assertStoredStatus(config, reserveId, "COMPLETED", deadline)
        assertStock(client.read("$books/$reserveBook", alice).json(HttpStatusCode.OK), reserved = 1, available = 0)

        val updated = client.patch("$books/$stockBook") {
            bearerAuth(librarian)
            contentType(ContentType.Application.Json)
            setBody("""{"totalCopies":0}""")
        }.json(HttpStatusCode.OK)
        assertStock(updated, reserved = 0, available = 0)
        assertStoredStatus(config, stockId, "COMPLETED", deadline)

        assertEquals(HttpStatusCode.NoContent, client.delete("$books/$archiveBook") { bearerAuth(librarian) }.status)
        assertStoredStatus(config, archiveId, "COMPLETED", deadline)
    }

    @Test
    fun issueRespectsPickupDeadlineAndReturnReleasesBorrowedCopy() = withServer { config, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val earlyBook = client.createBook(librarian)
        val lateBook = client.createBook(librarian)
        val earlyId = client.reserve(alice, earlyBook).json(HttpStatusCode.Created).text("id")
        val lateId = client.reserve(alice, lateBook).json(HttpStatusCode.Created).text("id")

        for (action in listOf("issue", "complete")) {
            client.post("$reservations/$earlyId/$action").assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
            client.decision(earlyId, action, alice).assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
            client.decision(UUID.randomUUID().toString(), action, librarian)
                .assertError(HttpStatusCode.NotFound, "RESERVATION_NOT_FOUND")
            client.decision(earlyId, action, librarian)
                .assertError(HttpStatusCode.Conflict, "INVALID_RESERVATION_STATE")
        }

        val approved = client.decision(earlyId, "approve", librarian, """{"approvedDurationDays":28}""")
            .json(HttpStatusCode.OK)
        client.decision(lateId, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
        val deadline = Instant.parse(approved.text("pickupDeadlineAt"))
        clock.now = deadline.minusNanos(1)
        val issued = client.decision(earlyId, "issue", librarian).json(HttpStatusCode.OK)
        val issuedAt = deadline.minusNanos(1_000)
        assertEquals("ISSUED", issued.text("status"))
        assertEquals(14, issued.int("requestedDurationDays"))
        assertEquals(28, issued.int("approvedDurationDays"))
        assertEquals(issuedAt.toString(), issued.text("issuedAt"))
        assertEquals(issuedAt.plus(Duration.ofDays(28)).toString(), issued.text("dueAt"))
        assertEquals(approved["pickupDeadlineAt"], issued["pickupDeadlineAt"])
        assertTrue("student" in issued)
        assertEquals(issued, client.read("$reservations/$earlyId", librarian).json(HttpStatusCode.OK))
        assertStock(client.read("$books/$earlyBook", alice).json(HttpStatusCode.OK), 0, 0, borrowed = 1)

        clock.now = deadline
        assertStoredStatus(config, lateId, "APPROVED")
        client.decision(lateId, "issue", librarian).assertError(HttpStatusCode.Conflict, "PICKUP_EXPIRED")
        assertStoredStatus(config, lateId, "COMPLETED", deadline)
        clock.now = deadline.plusSeconds(1)
        client.decision(lateId, "issue", librarian).assertError(HttpStatusCode.Conflict, "PICKUP_EXPIRED")
        assertStoredStatus(config, lateId, "COMPLETED", deadline)
        assertStock(client.read("$books/$lateBook", alice).json(HttpStatusCode.OK), 0, 1)
        client.decision(earlyId, "issue", librarian).assertError(HttpStatusCode.Conflict, "INVALID_RESERVATION_STATE")

        val returnedAt = clock.instant()
        val returned = client.decision(earlyId, "complete", librarian).json(HttpStatusCode.OK)
        assertEquals("COMPLETED", returned.text("status"))
        assertEquals("RETURNED", returned.text("closeReason"))
        assertEquals(returnedAt.toString(), returned.text("closedAt"))
        assertEquals(issued["issuedAt"], returned["issuedAt"])
        assertEquals(issued["dueAt"], returned["dueAt"])
        assertStock(client.read("$books/$earlyBook", alice).json(HttpStatusCode.OK), 0, 1)
        clock.now = returnedAt.plusSeconds(1)
        client.decision(earlyId, "complete", librarian)
            .assertError(HttpStatusCode.Conflict, "INVALID_RESERVATION_STATE")
        assertStoredStatus(config, earlyId, "COMPLETED", returnedAt, "RETURNED")
    }

    @Test
    fun exactDueDateBlocksNewReservationsUntilBothOverdueBooksAreReturned() = withServer { config, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val studentId = auth.me(alice).id.toString()
        val studentPath = "/api/v1/students/$studentId"
        val overdueStudents = "/api/v1/students?overdueOnly=true"
        val otherStudent = auth.register(registration("otherstudent").copy(classLetter = "а"))
        students.decide(otherStudent.user.id, StudentApprovalDecision.APPROVE)
        val loans = List(2) {
            val book = client.createBook(librarian)
            val id = client.reserve(alice, book, 28).json(HttpStatusCode.Created).text("id")
            client.decision(id, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
            book to id
        }
        val issuedAt = clock.instant().plusSeconds(3600)
        val dueAt = issuedAt.plus(Duration.ofDays(14))
        clock.now = issuedAt
        for ((_, id) in loans) {
            val issued = client.decision(id, "issue", librarian).json(HttpStatusCode.OK)
            assertEquals(issuedAt.toString(), issued.text("issuedAt"))
            assertEquals(dueAt.toString(), issued.text("dueAt"))
        }

        clock.now = dueAt.minusNanos(1)
        val alreadyApproved = client.createBook(librarian)
        val approvedId = client.reserve(alice, alreadyApproved).json(HttpStatusCode.Created).text("id")
        client.decision(approvedId, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
        val nextBook = client.createBook(librarian)
        assertTrue(client.read("$reservations?status=OVERDUE", librarian).json(HttpStatusCode.OK).ids().isEmpty())
        assertEquals(loans.map { it.second }.toSet(),
            client.read("$reservations?status=ISSUED", librarian).json(HttpStatusCode.OK).ids().toSet())
        assertEquals(JsonPrimitive(false), client.read(studentPath, librarian).json(HttpStatusCode.OK)["hasOverdue"])
        assertTrue(client.read(overdueStudents, librarian).json(HttpStatusCode.OK).ids().isEmpty())

        clock.now = dueAt
        for ((book, id) in loans) {
            assertStoredStatus(config, id, "ISSUED")
            assertEquals("OVERDUE", client.read("$reservations/$id", alice).json(HttpStatusCode.OK).text("status"))
            assertStock(client.read("$books/$book", alice).json(HttpStatusCode.OK), 0, 0, borrowed = 1)
        }
        assertEquals(loans.map { it.second }.toSet(),
            client.read("$reservations?status=OVERDUE", librarian).json(HttpStatusCode.OK).ids().toSet())
        val debtors = client.get(overdueStudents) {
            bearerAuth(librarian)
            parameter("grade", 5)
            parameter("classLetter", "а")
            parameter("accountStatus", "ACTIVE")
        }.json(HttpStatusCode.OK)
        assertEquals(1, debtors.int("total"))
        val debtor = debtors.getValue("items").jsonArray.single().jsonObject
        assertEquals(studentId, debtor.text("id"))
        assertEquals(JsonPrimitive(true), debtor["hasOverdue"])
        assertEquals(debtor, client.read(studentPath, librarian).json(HttpStatusCode.OK))
        val allStudents = client.read("/api/v1/students?overdueOnly=false", librarian).json(HttpStatusCode.OK)
        assertEquals(setOf(studentId, otherStudent.user.id.toString()), allStudents.ids().toSet())
        assertEquals(debtor, client.patch(studentPath) {
            bearerAuth(librarian)
            contentType(ContentType.Application.Json)
            setBody("""{"grade":5}""")
        }.json(HttpStatusCode.OK))
        assertTrue(client.read("$reservations?status=ISSUED", librarian).json(HttpStatusCode.OK).ids().isEmpty())
        client.reserve(alice, nextBook).assertError(HttpStatusCode.Conflict, "OVERDUE_BLOCK")
        assertEquals("ISSUED", client.decision(approvedId, "issue", librarian).json(HttpStatusCode.OK).text("status"))

        val (lastBook, lastId) = loans.last()
        // Exercise both the effective and the stored OVERDUE states without a running scheduler.
        connection(config).use { sql ->
            sql.prepareStatement("UPDATE reservations SET status = 'OVERDUE' WHERE id = ?").use { statement ->
                statement.setObject(1, UUID.fromString(lastId))
                assertEquals(1, statement.executeUpdate())
            }
        }
        val (firstBook, firstId) = loans.first()
        clock.now = dueAt.plusSeconds(60)
        client.decision(firstId, "complete", librarian).json(HttpStatusCode.OK)
        assertStoredStatus(config, firstId, "COMPLETED", clock.instant(), "RETURNED")
        assertStock(client.read("$books/$firstBook", alice).json(HttpStatusCode.OK), 0, 1)
        assertEquals(listOf(studentId), client.read(overdueStudents, librarian).json(HttpStatusCode.OK).ids())
        client.reserve(alice, nextBook).assertError(HttpStatusCode.Conflict, "OVERDUE_BLOCK")

        clock.now = dueAt.plusSeconds(120)
        client.decision(lastId, "complete", librarian).json(HttpStatusCode.OK)
        assertStoredStatus(config, lastId, "COMPLETED", clock.instant(), "RETURNED")
        assertStock(client.read("$books/$lastBook", alice).json(HttpStatusCode.OK), 0, 1)
        assertEquals(JsonPrimitive(false), client.read(studentPath, librarian).json(HttpStatusCode.OK)["hasOverdue"])
        assertTrue(client.read(overdueStudents, librarian).json(HttpStatusCode.OK).ids().isEmpty())
        client.reserve(alice, nextBook).json(HttpStatusCode.Created)
    }

    private fun assertStoredStatus(
        config: DatabaseConfig,
        id: String,
        status: String,
        closedAt: Instant? = null,
        reason: String = "PICKUP_EXPIRED",
    ) {
        connection(config).use { sql ->
            sql.prepareStatement("SELECT status, closed_at, close_reason FROM reservations WHERE id = ?").use { statement ->
                statement.setObject(1, UUID.fromString(id))
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals(status, rows.getString("status"))
                    if (closedAt != null) {
                        assertEquals(closedAt, rows.getTimestamp("closed_at").toInstant())
                        assertEquals(reason, rows.getString("close_reason"))
                    }
                }
            }
        }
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
                val favoriteRepository = PostgresFavoriteRepository(bookRepository)
                testApplication {
                    application {
                        configureServer(
                            auth, students = students, books = BookService(bookRepository, favoriteRepository, clock),
                            reservations = ReservationService(bookRepository, PostgresReservationRepository(favoriteRepository), clock),
                            favorites = FavoriteService(bookRepository, favoriteRepository, clock),
                        )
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

    private suspend fun HttpClient.decision(
        id: String,
        action: String,
        token: String,
        body: String? = null,
        bodyType: ContentType = ContentType.Application.Json,
    ) = post("$reservations/$id/$action") {
        bearerAuth(token)
        if (body != null) {
            contentType(bodyType)
            setBody(body)
        }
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

    private suspend fun HttpResponse.assertNoContent() {
        val body = bodyAsText()
        assertEquals(HttpStatusCode.NoContent, status, body)
        assertEquals("", body)
    }

    private fun assertStock(book: JsonObject, reserved: Int, available: Int, borrowed: Int = 0) {
        assertEquals(reserved, book.int("reservedCopies"))
        assertEquals(borrowed, book.int("borrowedCopies"))
        assertEquals(available, book.int("availableCopies"))
        assertEquals(reserved + borrowed + available, book.int("totalCopies"))
    }

    private fun JsonObject.ids() = getValue("items").jsonArray.map { it.jsonObject.text("id") }
    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private fun JsonObject.int(name: String) = getValue(name).jsonPrimitive.int
}
