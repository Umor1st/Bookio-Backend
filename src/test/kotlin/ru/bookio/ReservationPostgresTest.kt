package ru.bookio

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.TestApplication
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
import ru.bookio.application.auth.AuthService
import ru.bookio.application.auth.CreateLibrarian
import ru.bookio.application.auth.CreateLibrarianResult
import ru.bookio.application.auth.DeleteOwnAccount
import ru.bookio.application.books.BookService
import ru.bookio.application.favorites.FavoriteService
import ru.bookio.application.reservations.ReservationService
import ru.bookio.application.reviews.ReviewService
import ru.bookio.application.students.StudentApprovalDecision
import ru.bookio.application.students.StudentService
import ru.bookio.bootstrap.configureServer
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.model.Registration
import ru.bookio.infrastructure.database.*
import ru.bookio.infrastructure.scheduler.startReservationTransitions
import ru.bookio.infrastructure.security.BCryptPasswordHasher
import ru.bookio.infrastructure.security.SecureTokens

class ReservationPostgresTest : PostgresIntegrationTest() {
    private val clock = object : Clock() {
        @Volatile var now: Instant = Instant.parse("2026-01-01T12:00:00Z")
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = fixed(now, zone)
    }
    private val books = "/api/v1/books"
    private val reservations = "/api/v1/reservations"
    private val favorites = "/api/v1/favorites"
    private val me = "/api/v1/auth/me"

    @Test
    fun accountDeletionErasesPrivateDataAndKeepsHistoryEvenAfterReregistration() = withServer { config, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val aliceId = auth.me(alice).id
        val secondDevice = auth.login("alice", "password").token
        val bob = activeToken(auth, students, "bob")
        val book = client.createBook(librarian)
        val bookPath = "$books/$book"

        client.deleteAccount(librarian).assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
        client.deleteAccount(alice, "incorrect").assertError(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS")
        client.read(me, alice).json(HttpStatusCode.OK)

        suspend fun borrowAndReturn(token: String): String {
            val id = client.reserve(token, book).json(HttpStatusCode.Created).text("id")
            client.decision(id, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
            client.decision(id, "issue", librarian).json(HttpStatusCode.OK)
            client.decision(id, "complete", librarian).json(HttpStatusCode.OK)
            return id
        }

        val returned = borrowAndReturn(alice)
        borrowAndReturn(bob)
        client.saveReview("$bookPath/my-review", alice, 5, "Alice").json(HttpStatusCode.OK)
        client.saveReview("$bookPath/my-review", bob, 1, "Bob").json(HttpStatusCode.OK)
        client.put("$favorites/$book") { bearerAuth(alice) }.assertNoContent()
        val rejected = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
        client.decision(rejected, "reject", librarian, """{"reason":"Private explanation"}""").json(HttpStatusCode.OK)
        val expired = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
        val approved = client.decision(expired, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
        clock.now = Instant.parse(approved.text("pickupDeadlineAt"))

        val privateHistory = client.read("$reservations/$rejected", librarian).json(HttpStatusCode.OK)
        assertEquals("Private explanation", privateHistory.text("rejectionReason"))
        assertEquals(JsonNull, privateHistory.getValue("student").jsonObject["middleName"])
        val returnedBefore = client.read("$reservations/$returned", librarian).json(HttpStatusCode.OK)
        connection(config).use { sql ->
            sql.createStatement().use { statement ->
                statement.execute("""
                    CREATE FUNCTION fail_account_deletion() RETURNS trigger LANGUAGE plpgsql AS
                    'BEGIN RAISE EXCEPTION ''forced account deletion failure''; END;'
                """.trimIndent())
                statement.execute("""
                    CREATE TRIGGER fail_account_deletion BEFORE UPDATE ON users FOR EACH ROW
                    WHEN (NEW.deleted_at IS NOT NULL) EXECUTE FUNCTION fail_account_deletion()
                """.trimIndent())
            }
        }
        client.deleteAccount(alice).assertError(HttpStatusCode.InternalServerError, "INTERNAL_ERROR")
        for (token in listOf(alice, secondDevice)) client.read(me, token).json(HttpStatusCode.OK)
        assertEquals(book, client.read(favorites, alice).json(HttpStatusCode.OK).ids().single())
        assertRating(client.read(bookPath, alice).json(HttpStatusCode.OK), 3.0, 2)
        assertEquals(privateHistory, client.read("$reservations/$rejected", librarian).json(HttpStatusCode.OK))
        assertStoredStatus(config, expired, "APPROVED")
        connection(config).use { sql ->
            sql.createStatement().use { it.execute("DROP TRIGGER fail_account_deletion ON users") }
        }

        client.deleteAccount(alice).assertNoContent()
        for (token in listOf(alice, secondDevice)) client.read(me, token).assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
        client.deleteAccount(alice).assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
        client.read("/api/v1/students/$aliceId", librarian).assertError(HttpStatusCode.NotFound, "STUDENT_NOT_FOUND")
        assertFalse(aliceId.toString() in client.read("/api/v1/students", librarian).json(HttpStatusCode.OK).ids())
        val oldLogin = assertFailsWith<AuthError> { auth.login("alice", "password") }
        assertEquals("INVALID_CREDENTIALS", oldLogin.code.name)
        assertRating(client.read(bookPath, librarian).json(HttpStatusCode.OK), 1.0, 1)
        assertStoredStatus(config, expired, "COMPLETED", clock.now)
        connection(config).use { sql ->
            sql.prepareStatement("""
                SELECT deleted_at, login, password_hash, last_name, first_name, middle_name, grade, class_letter,
                    (SELECT count(*) FROM sessions WHERE user_id = users.id),
                    (SELECT count(*) FROM favorites WHERE student_id = users.id),
                    (SELECT count(*) FROM reviews WHERE student_id = users.id),
                    (SELECT rejection_reason FROM reservations WHERE id = ?)
                FROM users WHERE id = ?
            """.trimIndent()).use { statement ->
                statement.setObject(1, UUID.fromString(rejected))
                statement.setObject(2, aliceId)
                statement.executeQuery().use { row ->
                    assertTrue(row.next())
                    assertNotNull(row.getTimestamp(1))
                    for (column in 2..8) assertNull(row.getObject(column))
                    for (column in 9..11) assertEquals(0, row.getInt(column))
                    assertNull(row.getString(12))
                }
            }
        }

        assertNotEquals(aliceId, auth.register(registration("alice")).user.id)
        val deletedStudent = buildJsonObject { put("id", aliceId.toString()); put("deleted", true) }
        val history = client.read("$reservations/$returned", librarian).json(HttpStatusCode.OK)
        assertEquals(deletedStudent, history["student"])
        assertEquals(returnedBefore - "student", history - "student")
        val rejectedHistory = client.read("$reservations?status=REJECTED", librarian).json(HttpStatusCode.OK)
            .getValue("items").jsonArray.single().jsonObject
        assertEquals(rejected, rejectedHistory.text("id"))
        assertEquals(deletedStudent, rejectedHistory["student"])
        assertEquals(JsonNull, rejectedHistory["rejectionReason"])
    }

    @Test
    fun accountDeletionBlocksOpenReservationsAndLoans() = withReservationService { _, auth, students, service ->
        val librarian = auth.login("librarian", "password").token
        val token = activeToken(auth, students, "alice")
        val book = client.createBook(librarian)
        val id = client.reserve(token, book).json(HttpStatusCode.Created).text("id")
        suspend fun assertBlocked() =
            client.deleteAccount(token).assertError(HttpStatusCode.Conflict, "ACCOUNT_HAS_ACTIVE_RESERVATIONS")

        assertBlocked()
        client.decision(id, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
        assertBlocked()
        val issued = client.decision(id, "issue", librarian).json(HttpStatusCode.OK)
        assertBlocked()
        clock.now = Instant.parse(issued.text("dueAt"))
        assertBlocked()
        service.applyDueTransitions()
        assertBlocked()
        client.decision(id, "complete", librarian).json(HttpStatusCode.OK)

        val next = client.reserve(token, book).json(HttpStatusCode.Created).text("id")
        client.decision(next, "cancel", token).json(HttpStatusCode.OK)
        client.deleteAccount(token).assertNoContent()
    }

    @Test
    fun pendingAndRejectedStudentsCanDeleteTheirAccounts() = withServer { _, auth, students ->
        val pending = auth.register(registration("pending"))
        val rejected = auth.register(registration("rejected"))
        students.decide(rejected.user.id, StudentApprovalDecision.REJECT)
        client.deleteAccount(pending.token).assertNoContent()
        client.deleteAccount(rejected.token).assertNoContent()
        assertNotEquals(rejected.user.id, auth.register(registration("rejected")).user.id)
    }

    @Test
    fun deletionRechecksSessionAfterWaitingForStudentLock() = withServer { config, auth, _ ->
        val student = auth.register(registration("alice"))
        val secondDevice = auth.login("alice", "password")
        coroutineScope {
            connection(config).use { lock ->
                lock.autoCommit = false
                lock.prepareStatement("SELECT id FROM users WHERE id = ? FOR UPDATE").use { statement ->
                    statement.setObject(1, student.user.id)
                    statement.executeQuery().use { assertTrue(it.next()) }
                }
                val deletion = async { client.deleteAccount(student.token) }
                awaitBlockedWriters(config, 1)
                client.post("/api/v1/auth/logout") { bearerAuth(student.token) }.assertNoContent()
                lock.commit()
                deletion.await().assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
            }
        }
        client.read(me, secondDevice.token).json(HttpStatusCode.OK)
    }

    @Test
    fun deletionSerializesWithReservationCreation() = withServer { config, auth, students ->
        val librarian = auth.login("librarian", "password").token
        for (deleteFirst in listOf(true, false)) {
            val token = activeToken(auth, students, "student-$deleteFirst")
            val book = client.createBook(librarian)
            val id = client.reserve(token, book).json(HttpStatusCode.Created).text("id")
            val approved = client.decision(id, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
            clock.now = Instant.parse(approved.text("pickupDeadlineAt"))
            val delete = suspend { client.deleteAccount(token) }
            val create = suspend { client.reserve(token, book) }
            if (deleteFirst) {
                val (deletion, creation) = race(config, book, delete, create, ordered = true)
                deletion.assertNoContent()
                creation.assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
                assertEquals(emptyList(), client.read(reservations, librarian).json(HttpStatusCode.OK).ids())
            } else {
                val (creation, deletion) = race(config, book, create, delete, ordered = true)
                deletion.assertError(HttpStatusCode.Conflict, "ACCOUNT_HAS_ACTIVE_RESERVATIONS")
                val created = creation.json(HttpStatusCode.Created).text("id")
                assertEquals(listOf(created), client.read(reservations, librarian).json(HttpStatusCode.OK).ids())
                client.read(me, token).json(HttpStatusCode.OK)
            }
            assertStoredStatus(config, id, "COMPLETED", clock.now)
        }
    }

    @Test
    fun reviewsRequireIssueAndKeepPersonalStateThroughArchive() = withServer { _, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val bob = activeToken(auth, students, "bob")
        val book = client.createBook(librarian)
        val bookPath = "$books/$book"
        val reviewsPath = "$bookPath/reviews"
        val myReviewPath = "$bookPath/my-review"
        val reservationId = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
        val reservationPath = "$reservations/$reservationId"

        assertEquals(JsonPrimitive(false), client.read(bookPath, alice).json(HttpStatusCode.OK)["canReview"])
        client.saveReview(myReviewPath, alice, 5, "Хорошая книга")
            .assertError(HttpStatusCode.Conflict, "REVIEW_NOT_ALLOWED")
        client.decision(reservationId, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
        client.saveReview(myReviewPath, alice, 5, "Хорошая книга")
            .assertError(HttpStatusCode.Conflict, "REVIEW_NOT_ALLOWED")
        client.decision(reservationId, "issue", librarian).json(HttpStatusCode.OK)
        assertEquals(JsonPrimitive(true), client.read(bookPath, alice).json(HttpStatusCode.OK)["canReview"])
        client.decision(reservationId, "complete", librarian).json(HttpStatusCode.OK)
        client.saveReview(myReviewPath, bob, 2, "От другого ученика")
            .assertError(HttpStatusCode.Conflict, "REVIEW_NOT_ALLOWED")

        val saved = client.saveReview(myReviewPath, alice, 5, "  Хорошая книга  ").json(HttpStatusCode.OK)
        assertRating(saved, 5.0, 1)
        val review = saved.getValue("myReview").jsonObject
        assertEquals(setOf("id", "bookId", "author", "rating", "text", "createdAt", "updatedAt"), review.keys)
        assertEquals("Иван И.", review.text("author"))
        assertEquals("Хорошая книга", review.text("text"))
        assertEquals(book, review.text("bookId"))
        clock.now = clock.now.plusSeconds(1)
        assertEquals(saved, client.saveReview(myReviewPath, alice, 5, "Хорошая книга").json(HttpStatusCode.OK))

        for (reader in listOf(alice, librarian)) {
            val page = client.read("$reviewsPath?limit=1", reader).json(HttpStatusCode.OK)
            assertEquals(1, page.int("total"))
            assertEquals(review, page.getValue("items").jsonArray.single())
        }
        val detail = client.read(bookPath, alice).json(HttpStatusCode.OK)
        assertRating(detail, 5.0, 1)
        assertEquals(JsonPrimitive(true), detail["canReview"])
        assertEquals(review, detail["myReview"])
        for (reader in listOf(bob, librarian)) {
            val otherDetail = client.read(bookPath, reader).json(HttpStatusCode.OK)
            assertEquals(JsonPrimitive(false), otherDetail["canReview"])
            assertEquals(JsonNull, otherDetail["myReview"])
        }
        assertRating(client.read(books, alice).json(HttpStatusCode.OK)
            .getValue("items").jsonArray.single().jsonObject, 5.0, 1)
        client.put("$favorites/$book") { bearerAuth(alice) }.assertNoContent()
        assertRating(client.read(favorites, alice).json(HttpStatusCode.OK)
            .getValue("items").jsonArray.single().jsonObject, 5.0, 1)
        assertEquals(JsonPrimitive(true), client.read(reservationPath, alice).json(HttpStatusCode.OK)["hasMyReview"])
        assertFalse("hasMyReview" in client.read(reservationPath, librarian).json(HttpStatusCode.OK))

        val bobReservation = client.reserve(bob, book).json(HttpStatusCode.Created).text("id")
        client.decision(bobReservation, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
        client.decision(bobReservation, "issue", librarian).json(HttpStatusCode.OK)
        client.decision(bobReservation, "complete", librarian).json(HttpStatusCode.OK)
        val second = client.saveReview(myReviewPath, bob, 2, "От другого ученика").json(HttpStatusCode.OK)
        assertRating(second, 3.5, 2)
        assertEquals(second.getValue("myReview").jsonObject.text("id"),
            client.read("$reviewsPath?limit=1", alice).json(HttpStatusCode.OK).ids().single())
        assertEquals(review.text("id"),
            client.read("$reviewsPath?limit=1&offset=1", alice).json(HttpStatusCode.OK).ids().single())

        val updated = client.saveReview(myReviewPath, alice, 4, "Новый текст").json(HttpStatusCode.OK)
        assertRating(updated, 3.0, 2)
        val edited = updated.getValue("myReview").jsonObject
        assertEquals(review["id"], edited["id"])
        assertEquals(review["createdAt"], edited["createdAt"])
        assertEquals(clock.now.toString(), edited.text("updatedAt"))
        assertNotEquals(review["updatedAt"], edited["updatedAt"])

        client.delete(bookPath) { bearerAuth(librarian) }.assertNoContent()
        for (reader in listOf(alice, librarian)) {
            client.read(reviewsPath, reader).assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        }
        client.saveReview(myReviewPath, alice, 4, "Новый текст").assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        val history = client.read("$reservations/my?group=completed", alice).json(HttpStatusCode.OK)
            .getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), history.getValue("book").jsonObject["archived"])
        assertEquals(JsonPrimitive(true), history["hasMyReview"])
        repeat(2) {
            val deleted = client.delete(myReviewPath) { bearerAuth(alice) }.json(HttpStatusCode.OK)
            assertRating(deleted, 2.0, 1)
            assertEquals(JsonNull, deleted["myReview"])
        }
        assertEquals(JsonPrimitive(false), client.read(reservationPath, alice).json(HttpStatusCode.OK)["hasMyReview"])
        assertEquals(JsonPrimitive(true),
            client.read("$reservations/$bobReservation", bob).json(HttpStatusCode.OK)["hasMyReview"])
        client.post("$bookPath/restore") { bearerAuth(librarian) }.json(HttpStatusCode.OK)
        assertEquals(listOf(second.getValue("myReview").jsonObject.text("id")),
            client.read(reviewsPath, alice).json(HttpStatusCode.OK).ids())
        val lastDeleted = client.delete(myReviewPath) { bearerAuth(bob) }.json(HttpStatusCode.OK)
        assertRating(lastDeleted, null, 0)
        assertEquals(JsonNull, lastDeleted["myReview"])
        assertRating(client.read(bookPath, alice).json(HttpStatusCode.OK), null, 0)
    }

    @Test
    fun reviewRolesValidationAndDatabaseUniqueness() = withServer { config, auth, students ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val pending = auth.register(registration("pending")).token
        val book = client.createBook(librarian)
        val reviewsPath = "$books/$book/reviews"
        val myReviewPath = "$books/$book/my-review"

        client.get(reviewsPath).assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
        client.put(myReviewPath).assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
        client.delete(myReviewPath).assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
        client.read(reviewsPath, pending).assertError(HttpStatusCode.Forbidden, "ACCOUNT_NOT_APPROVED")
        client.saveReview(myReviewPath, pending, 5, "Review")
            .assertError(HttpStatusCode.Forbidden, "ACCOUNT_NOT_APPROVED")
        client.delete(myReviewPath) { bearerAuth(pending) }.assertError(HttpStatusCode.Forbidden, "ACCOUNT_NOT_APPROVED")
        client.saveReview(myReviewPath, librarian, 5, "Review").assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
        client.delete(myReviewPath) { bearerAuth(librarian) }.assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
        client.read("$reviewsPath?limit=0", alice).assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        val missing = "$books/${UUID.randomUUID()}"
        client.read("$missing/reviews", alice).assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        client.saveReview("$missing/my-review", alice, 5, "Review")
            .assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")
        client.delete("$missing/my-review") { bearerAuth(alice) }.assertError(HttpStatusCode.NotFound, "BOOK_NOT_FOUND")

        val reservation = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
        client.decision(reservation, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
        client.decision(reservation, "issue", librarian).json(HttpStatusCode.OK)
        for ((rating, text) in listOf(0 to "Review", 6 to "Review", 5 to "  ", 5 to "x".repeat(1001))) {
            client.saveReview(myReviewPath, alice, rating, text).assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
        }
        val text = "📚".repeat(1000)
        val saved = coroutineScope {
            List(2) { async { client.saveReview(myReviewPath, alice, 1, " $text ").json(HttpStatusCode.OK) } }.awaitAll()
        }
        assertEquals(saved[0], saved[1])
        assertRating(saved.first(), 1.0, 1)
        assertEquals(text, saved.first().getValue("myReview").jsonObject.text("text"))

        connection(config).use { sql ->
            val duplicate = assertFailsWith<SQLException> {
                sql.createStatement().use {
                    it.executeUpdate("""
                        INSERT INTO reviews (id, student_id, book_id, rating, text, created_at, updated_at)
                        SELECT gen_random_uuid(), student_id, book_id, rating, text, created_at, updated_at FROM reviews
                    """.trimIndent())
                }
            }
            assertEquals("23505", duplicate.sqlState)
        }
    }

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
        // Фоновая задача выключена. Одну просрочку записываем вручную, чтобы проверить и сохранённый, и вычисленный OVERDUE.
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

    @Test
    fun startupPassPersistsMissedAndExactDeadlinesAndRepeatPreservesHistory() =
        withReservationService { config, auth, students, service ->
            val librarian = auth.login("librarian", "password").token
            val alice = activeToken(auth, students, "alice")
            suspend fun approve(): JsonObject {
                val book = client.createBook(librarian)
                val id = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
                return client.decision(id, "approve", librarian, """{"approvedDurationDays":14}""")
                    .json(HttpStatusCode.OK)
            }

            val missedPickup = approve()
            val loanId = approve().text("id")
            val issued = client.decision(loanId, "issue", librarian).json(HttpStatusCode.OK)
            val dueAt = Instant.parse(issued.text("dueAt"))
            clock.now = dueAt.minus(Duration.ofHours(72))
            val exactPickup = approve()
            clock.now = clock.now.plusSeconds(1)
            val futurePickupId = approve().text("id")
            val processingBook = client.createBook(librarian)
            val processingId = client.reserve(alice, processingBook).json(HttpStatusCode.Created).text("id")
            assertEquals(dueAt.toString(), exactPickup.text("pickupDeadlineAt"))
            val pickups = listOf(missedPickup, exactPickup)
            val ids = pickups.map { it.text("id") } + listOf(loanId, processingId, futurePickupId)

            clock.now = dueAt
            for (pickup in pickups) assertStoredStatus(config, pickup.text("id"), "APPROVED")
            assertStoredStatus(config, loanId, "ISSUED")
            val firstPass = CompletableDeferred<Unit>()
            val server = TestApplication {
                application {
                    startReservationTransitions {
                        service.applyDueTransitions()
                        firstPass.complete(Unit)
                    }
                }
            }
            server.start()
            try {
                withTimeout(5_000) { firstPass.await() }
            } finally {
                server.stop()
            }

            for (pickup in pickups) {
                assertStoredStatus(config, pickup.text("id"), "COMPLETED", Instant.parse(pickup.text("pickupDeadlineAt")))
            }
            assertStoredStatus(config, loanId, "OVERDUE")
            assertStoredStatus(config, processingId, "PROCESSING")
            assertStoredStatus(config, futurePickupId, "APPROVED")
            val saved = ids.map { client.read("$reservations/$it", librarian).json(HttpStatusCode.OK) }
            val overdue = saved[2]
            for (date in listOf("createdAt", "approvedAt", "pickupDeadlineAt", "issuedAt", "dueAt")) {
                assertEquals(issued[date], overdue[date])
            }

            clock.now = dueAt.plusNanos(999_999_999)
            service.applyDueTransitions()
            for (pickup in pickups) {
                assertStoredStatus(config, pickup.text("id"), "COMPLETED", Instant.parse(pickup.text("pickupDeadlineAt")))
            }
            assertStoredStatus(config, loanId, "OVERDUE")
            assertStoredStatus(config, futurePickupId, "APPROVED")
            assertEquals(saved, ids.map { client.read("$reservations/$it", librarian).json(HttpStatusCode.OK) })
        }

    @Test
    fun overduePassAndManualReturnUseTheSameBookLock() = withReservationService { config, auth, students, service ->
        val librarian = auth.login("librarian", "password").token
        val alice = activeToken(auth, students, "alice")
        val book = client.createBook(librarian)
        val id = client.reserve(alice, book).json(HttpStatusCode.Created).text("id")
        client.decision(id, "approve", librarian, """{"approvedDurationDays":14}""").json(HttpStatusCode.OK)
        val issued = client.decision(id, "issue", librarian).json(HttpStatusCode.OK)
        clock.now = Instant.parse(issued.text("dueAt"))

        val (response, _) = race(config, book,
            { client.decision(id, "complete", librarian) },
            { service.applyDueTransitions() },
        )
        val returned = response.json(HttpStatusCode.OK)
        assertEquals(issued["dueAt"], returned["dueAt"])
        assertStoredStatus(config, id, "COMPLETED", clock.instant(), "RETURNED")
        assertStock(client.read("$books/$book", alice).json(HttpStatusCode.OK), 0, 1)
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
                    assertEquals(closedAt, rows.getTimestamp("closed_at")?.toInstant())
                    assertEquals(reason.takeIf { closedAt != null }, rows.getString("close_reason"))
                }
            }
        }
    }

    private suspend fun <A, B> race(
        config: DatabaseConfig,
        bookId: String,
        first: suspend () -> A,
        second: suspend () -> B,
        ordered: Boolean = false,
    ) = coroutineScope {
        val (left, right) = connection(config).use { lock ->
            lock.autoCommit = false
            lock.prepareStatement("SELECT id FROM books WHERE id = ? FOR UPDATE").use { statement ->
                statement.setObject(1, UUID.fromString(bookId))
                statement.executeQuery().use { assertTrue(it.next()) }
            }
            val left = async { first() }
            if (ordered) awaitBlockedWriters(config, 1)
            val right = async { second() }
            awaitBlockedWriters(config, 2)
            lock.commit()
            left to right
        }
        left.await() to right.await()
    }

    private suspend fun awaitBlockedWriters(config: DatabaseConfig, count: Int) {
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
                    if (waiting >= count) break
                    delay(20)
                } while (true)
            }
        }
    }

    private fun connection(config: DatabaseConfig) =
        DriverManager.getConnection("jdbc:postgresql://${config.host}:${config.port}/${config.name}", config.user, config.password)

    private fun withServer(block: suspend ApplicationTestBuilder.(DatabaseConfig, AuthService, StudentService) -> Unit) =
        withReservationService { config, auth, students, _ -> block(config, auth, students) }

    private fun withReservationService(
        block: suspend ApplicationTestBuilder.(DatabaseConfig, AuthService, StudentService, ReservationService) -> Unit,
    ) {
        val config = databaseConfig
        DatabaseConnection.open(config).use { db ->
            val repository = PostgresAuthRepository(db.database)
            val passwords = BCryptPasswordHasher()
            val create = CreateLibrarian(repository, passwords, clock)
            assertEquals(CreateLibrarianResult.CREATED, create.execute("librarian", "Library", "User", null, "password"))
            val tokens = SecureTokens()
            val auth = AuthService(repository, passwords, tokens, clock)
            val students = StudentService(repository, clock)
            val bookRepository = PostgresBookRepository(db.database)
            val favoriteRepository = PostgresFavoriteRepository(bookRepository)
            val reviewRepository = PostgresReviewRepository()
            val reservationRepository = PostgresReservationRepository(favoriteRepository, reviewRepository)
            val reservationService = ReservationService(bookRepository, reservationRepository, clock, repository)
            testApplication {
                application {
                    configureServer(
                        auth, students = students,
                        books = BookService(bookRepository, favoriteRepository, clock, reservationRepository, reviewRepository),
                        reservations = reservationService,
                        favorites = FavoriteService(bookRepository, favoriteRepository, clock, repository),
                        reviews = ReviewService(bookRepository, reservationRepository, reviewRepository, clock, repository),
                        deleteAccount = DeleteOwnAccount(repository, bookRepository, reservationRepository, passwords, tokens, clock),
                    )
                }
                startApplication()
                block(config, auth, students, reservationService)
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

    private suspend fun HttpClient.deleteAccount(token: String, password: String = "password") = post("$me/delete") {
        bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject { put("password", password) }.toString())
    }

    private suspend fun HttpClient.saveReview(path: String, token: String, rating: Int, text: String) = put(path) {
        bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject {
            put("rating", rating)
            put("text", text)
        }.toString())
    }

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

    private fun assertRating(response: JsonObject, average: Double?, count: Int) {
        assertEquals(average, response.getValue("averageRating").jsonPrimitive.doubleOrNull)
        assertEquals(count, response.int("reviewCount"))
    }

    private fun JsonObject.ids() = getValue("items").jsonArray.map { it.jsonObject.text("id") }
    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private fun JsonObject.int(name: String) = getValue(name).jsonPrimitive.int
}
