package ru.bookio

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import kotlin.test.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.testcontainers.postgresql.PostgreSQLContainer
import ru.bookio.application.auth.AuthService
import ru.bookio.application.auth.CreateLibrarian
import ru.bookio.application.auth.CreateLibrarianResult
import ru.bookio.application.students.StudentApprovalDecision
import ru.bookio.application.students.StudentService
import ru.bookio.bootstrap.configureServer
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.model.*
import ru.bookio.domain.repository.AuthRepository
import ru.bookio.domain.repository.StudentRepository
import ru.bookio.infrastructure.database.DatabaseConfig
import ru.bookio.infrastructure.database.DatabaseConnection
import ru.bookio.infrastructure.database.PostgresAuthRepository
import ru.bookio.infrastructure.security.BCryptPasswordHasher
import ru.bookio.infrastructure.security.SecureTokens

class StudentApprovalPostgresTest {
    private val now = Instant.parse("2026-01-01T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val passwords = BCryptPasswordHasher()
    private val tokens = SecureTokens()
    private val studentsUrl = "/api/v1/students"

    @Test
    fun approvalContract() = withPostgres { db, repo ->
        val auth = AuthService(repo, passwords, tokens, clock)
        val students = StudentService(repo, clock)
        val librarian = auth.login("librarian", "password")
        val approved = auth.register(registration("approved", 3, "А", "Иванов", "Борис"))
        val rejected = auth.register(registration("rejected", 3, "а", "иванов", "Анна"))
        val pending = auth.register(registration("pending", 4, "А"))
        val expiredToken = tokens.generate()
        repo.transaction {
            repo.createSession(
                Session(UUID.randomUUID(), librarian.user.id, tokens.hash(expiredToken), now.minusSeconds(60), now),
            )
        }
        val revoked = auth.login("librarian", "password")
        auth.logout(revoked.token)

        testApplication {
            application { configureServer(auth, students = students) }
            for (token in listOf(null, "malformed", tokens.generate(), expiredToken, revoked.token)) {
                client.get(studentsUrl) { token?.let { bearerAuth(it) } }
                    .assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
                client.decide(approved.user.id, token, "ACTIVE")
                    .assertError(HttpStatusCode.Unauthorized, "INVALID_SESSION")
            }
            client.get(studentsUrl) { bearerAuth(pending.token) }
                .assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
            client.decide(approved.user.id, pending.token, "ACTIVE")
                .assertError(HttpStatusCode.Forbidden, "FORBIDDEN")
            transaction(db.database) { exec("UPDATE users SET status = 'PENDING' WHERE role = 'LIBRARIAN'") }
            client.get(studentsUrl) { bearerAuth(librarian.token) }
                .assertError(HttpStatusCode.Forbidden, "ACCOUNT_NOT_APPROVED")
            client.decide(approved.user.id, librarian.token, "ACTIVE")
                .assertError(HttpStatusCode.Forbidden, "ACCOUNT_NOT_APPROVED")
            transaction(db.database) { exec("UPDATE users SET status = 'ACTIVE' WHERE role = 'LIBRARIAN'") }

            for (id in listOf(UUID.randomUUID(), librarian.user.id)) {
                client.decide(id, librarian.token, "ACTIVE")
                    .assertError(HttpStatusCode.NotFound, "STUDENT_NOT_FOUND")
            }
            client.decide(approved.user.id, librarian.token, "PENDING")
                .assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
            client.patch("$studentsUrl/1-1-1-1-1/status") {
                bearerAuth(librarian.token)
                contentType(ContentType.Application.Json)
                setBody("""{"status":"ACTIVE"}""")
            }.assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
            client.patch("$studentsUrl/${approved.user.id}/status") {
                bearerAuth(librarian.token)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
            client.patch("$studentsUrl/${approved.user.id}/status") {
                bearerAuth(librarian.token)
                contentType(ContentType.Text.Plain)
                setBody("ACTIVE")
            }.assertError(HttpStatusCode.UnsupportedMediaType, "UNSUPPORTED_MEDIA_TYPE")
            for (query in listOf("accountStatus=unknown", "accountStatus=", "limit=101", "offset=-1")) {
                client.get("$studentsUrl?$query") { bearerAuth(librarian.token) }
                    .assertError(HttpStatusCode.BadRequest, "INVALID_DATA")
            }

            val firstPage = client.get("$studentsUrl?accountStatus=PENDING&limit=1") { bearerAuth(librarian.token) }
                .jsonBody(HttpStatusCode.OK)
            assertEquals(3, firstPage.getValue("total").jsonPrimitive.int)
            assertEquals(1, firstPage.getValue("limit").jsonPrimitive.int)
            assertEquals(0, firstPage.getValue("offset").jsonPrimitive.int)
            assertEquals(rejected.user.id.toString(), firstPage.students().single().text("id"))
            val secondPage = client.get("$studentsUrl?accountStatus=PENDING&limit=1&offset=1") { bearerAuth(librarian.token) }
                .jsonBody(HttpStatusCode.OK)
            assertEquals(approved.user.id.toString(), secondPage.students().single().text("id"))
            val emptyPage = client.get("$studentsUrl?accountStatus=PENDING&offset=3") { bearerAuth(librarian.token) }
                .jsonBody(HttpStatusCode.OK)
            assertEquals(3, emptyPage.getValue("total").jsonPrimitive.int)
            assertTrue(emptyPage.students().isEmpty())

            for ((session, status, otherStatus) in listOf(
                Triple(approved, "ACTIVE", "REJECTED"),
                Triple(rejected, "REJECTED", "ACTIVE"),
            )) {
                val decision = client.decide(session.user.id, librarian.token, status).jsonBody(HttpStatusCode.OK)
                assertEquals(setOf("id", "login", "lastName", "firstName", "middleName", "grade", "classLetter", "role", "status", "hasOverdue"), decision.keys)
                assertEquals(session.user.id.toString(), decision.text("id"))
                assertEquals(status, decision.text("status"))
                assertEquals("STUDENT", decision.text("role"))
                assertEquals(3, decision.getValue("grade").jsonPrimitive.int)
                assertEquals(JsonNull, decision["middleName"])
                assertFalse(decision.getValue("hasOverdue").jsonPrimitive.boolean)
                val repeated = client.decide(session.user.id, librarian.token, status).jsonBody(HttpStatusCode.OK)
                assertEquals(decision, repeated)
                client.decide(session.user.id, librarian.token, otherStatus)
                    .assertError(HttpStatusCode.Conflict, "INVALID_ACCOUNT_STATE")
                assertEquals(status, client.me(session.token).text("status"))
            }
            val all = client.get(studentsUrl) { bearerAuth(librarian.token) }.jsonBody(HttpStatusCode.OK)
            assertEquals(20, all.getValue("limit").jsonPrimitive.int)
            assertEquals(listOf("REJECTED", "ACTIVE", "PENDING"), all.students().map { it.text("status") })
            assertEquals(pending.user.id.toString(), client.get("$studentsUrl?accountStatus=PENDING") {
                bearerAuth(librarian.token)
            }.jsonBody(HttpStatusCode.OK).students().single().text("id"))

            val raced = coroutineScope {
                val approve = async { client.decide(pending.user.id, librarian.token, "ACTIVE") }
                val reject = async { client.decide(pending.user.id, librarian.token, "REJECTED") }
                listOf(approve.await(), reject.await())
            }
            val finalStatus = raced.single { it.status == HttpStatusCode.OK }.jsonBody(HttpStatusCode.OK).text("status")
            raced.single { it.status != HttpStatusCode.OK }.assertError(HttpStatusCode.Conflict, "INVALID_ACCOUNT_STATE")
            assertEquals(finalStatus, client.me(pending.token).text("status"))
        }
    }

    @Test
    fun rejectedDecisionAndReregistrationLockTheSameRow() = withPostgres { _, repo ->
        val auth = AuthService(repo, passwords, tokens, clock)
        val input = registration("student", 3, "А")
        val original = auth.register(input)
        val locked = CountDownLatch(1)
        val registering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delayedDecision = object : StudentRepository by repo {
            override fun findStudentForUpdate(id: UUID): Student? {
                val student = repo.findStudentForUpdate(id)
                locked.countDown()
                check(release.await(20, TimeUnit.SECONDS))
                return student
            }
        }
        val observedRegistration = object : AuthRepository by repo {
            override fun findUser(login: String, lock: Boolean): User? {
                if (lock) registering.countDown()
                return repo.findUser(login, lock)
            }
        }
        val students = StudentService(delayedDecision, clock)
        val registration = AuthService(observedRegistration, passwords, tokens, clock)
        val decision = async { students.decide(original.user.id, StudentApprovalDecision.REJECT) }
        try {
            assertTrue(withContext(Dispatchers.IO) { locked.await(20, TimeUnit.SECONDS) })
            val renewed = async { registration.register(input.copy(firstName = "Сергей", password = "newpass1")) }
            assertTrue(withContext(Dispatchers.IO) { registering.await(20, TimeUnit.SECONDS) })
            release.countDown()
            assertEquals(AccountStatus.REJECTED, decision.await().status)
            val current = auth.me(renewed.await().token)
            assertEquals(original.user.id, current.id)
            assertEquals(AccountStatus.PENDING, current.status)
            assertEquals("Сергей", current.firstName)
            assertEquals(AuthErrorCode.INVALID_SESSION, assertFailsWith<AuthError> { auth.me(original.token) }.code)
        } finally {
            release.countDown()
        }
    }

    private fun withPostgres(block: suspend CoroutineScope.(DatabaseConnection, PostgresAuthRepository) -> Unit) =
        runBlocking {
            PostgreSQLContainer("postgres:17").use { postgres ->
                postgres.start()
                val config = DatabaseConfig(postgres.host, postgres.firstMappedPort, postgres.databaseName, postgres.username, postgres.password)
                DatabaseConnection.open(config).use { db ->
                    val repo = PostgresAuthRepository(db.database)
                    val create = CreateLibrarian(repo, passwords, clock)
                    assertEquals(CreateLibrarianResult.CREATED, create.execute("librarian", "Library", "User", null, "password"))
                    coroutineScope { block(db, repo) }
                }
            }
        }

    private fun registration(login: String, grade: Int, letter: String, lastName: String = "Иванов", firstName: String = "Иван") =
        Registration(login, "password", lastName, firstName, null, grade, letter)

    private suspend fun HttpClient.decide(id: UUID, token: String?, status: String) =
        patch("$studentsUrl/$id/status") {
            token?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody("""{"status":"$status"}""")
        }

    private suspend fun HttpClient.me(token: String) =
        get("/api/v1/auth/me") { bearerAuth(token) }.jsonBody(HttpStatusCode.OK)

    private suspend fun HttpResponse.jsonBody(expectedStatus: HttpStatusCode): JsonObject {
        val body = bodyAsText()
        assertEquals(expectedStatus, status, body)
        return Json.parseToJsonElement(body).jsonObject
    }

    private suspend fun HttpResponse.assertError(expectedStatus: HttpStatusCode, code: String) =
        assertEquals(code, jsonBody(expectedStatus).getValue("error").jsonObject.text("code"))

    private fun JsonObject.students() = getValue("items").jsonArray.map { it.jsonObject }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
}
