package ru.bookio

import java.time.Clock
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import ru.bookio.application.auth.AuthService
import ru.bookio.application.auth.CreateLibrarian
import ru.bookio.application.books.BookService
import ru.bookio.application.reservations.ReservationService
import ru.bookio.application.students.MiddleNameChange
import ru.bookio.application.students.StudentPatch
import ru.bookio.application.students.UpdateStudentAccount
import ru.bookio.application.students.UpdateStudentAccountResult
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.model.AccountStatus
import ru.bookio.domain.model.BookFields
import ru.bookio.domain.model.Registration
import ru.bookio.infrastructure.database.*
import ru.bookio.infrastructure.security.BCryptPasswordHasher
import ru.bookio.infrastructure.security.SecureTokens

class StudentAccountAdministrationTest : PostgresIntegrationTest() {
    @Test
    fun updatesTheSameAccountAndRevokesSessionsOnlyOnPasswordChange() = runBlocking {
        DatabaseConnection.open(databaseConfig).use { db ->
            val accounts = PostgresAuthRepository(db.database)
            val books = PostgresBookRepository(db.database)
            val favorites = PostgresFavoriteRepository(books)
            val reviews = PostgresReviewRepository()
            val reservations = PostgresReservationRepository(favorites, reviews)
            val passwords = BCryptPasswordHasher()
            val clock = Clock.systemUTC()
            val auth = AuthService(accounts, passwords, SecureTokens(), clock)
            val update = UpdateStudentAccount(accounts, books, reservations, passwords, clock)
            val student = auth.register(Registration("student", "original-pass", "Old", "Name", "Middle", 8, "A"))
            CreateLibrarian(accounts, passwords, clock).execute("librarian", "Library", "Name", null, "library-pass")
            assertNull(update.find("librarian"))

            val original = assertNotNull(update.find("STUDENT"))
            val noProfileChanges = StudentPatch(null, null, null, null, null)
            assertEquals(UpdateStudentAccountResult.NO_CHANGES, update.execute(original, original, null))
            val renamed = update.preview(
                original, StudentPatch(" New ", " Corrected ", MiddleNameChange(null), 9, " B "),
                "Renamed", AccountStatus.ACTIVE,
            )
            assertEquals(
                UpdateStudentAccountResult.LOGIN_IN_USE,
                update.execute(original, renamed.copy(login = "librarian"), "unused-pass"),
            )
            assertEquals(original, auth.me(student.token))
            assertEquals(UpdateStudentAccountResult.UPDATED, update.execute(original, renamed, null))
            assertEquals(student.user.id, renamed.id)
            assertEquals("renamed", renamed.login)
            assertEquals("New", renamed.lastName)
            assertEquals("Corrected", renamed.firstName)
            assertNull(renamed.middleName)
            assertEquals(9, renamed.grade)
            assertEquals("B", renamed.classLetter)
            assertEquals(AccountStatus.ACTIVE, renamed.status)
            assertEquals(renamed, auth.me(student.token))
            assertEquals(UpdateStudentAccountResult.ACCOUNT_CHANGED, update.execute(original, renamed, "stale-pass"))

            val book = BookService(books, favorites, clock, reservations, reviews).create(
                BookFields("Title", listOf("Author"), listOf("Genre"), "Publisher", 2024, 1, true),
            )
            val circulation = ReservationService(books, reservations, clock, accounts)
            val reservationId = circulation.create(renamed.id, book.id, 14).reservation.id
            circulation.approve(reservationId, 14)
            val issued = circulation.issue(reservationId)
            val rejected = update.preview(renamed, noProfileChanges, null, AccountStatus.REJECTED)
            assertEquals(UpdateStudentAccountResult.ACTIVE_RESERVATIONS, update.execute(renamed, rejected, "blocked-pass"))
            assertEquals(renamed, auth.me(student.token))

            assertEquals(UpdateStudentAccountResult.UPDATED, update.execute(renamed, renamed, "new-password"))
            assertEquals(AuthErrorCode.INVALID_SESSION, assertFailsWith<AuthError> { auth.me(student.token) }.code)
            assertEquals(AuthErrorCode.INVALID_CREDENTIALS, assertFailsWith<AuthError> {
                auth.login("renamed", "original-pass")
            }.code)
            val reset = auth.login("renamed", "new-password").user
            assertEquals(renamed.copy(passwordHash = reset.passwordHash), reset)
            val retainedIssue = assertNotNull(accounts.transaction {
                reservations.find(reservationId, reset.id, clock.instant())
            })
            assertEquals(issued.reservation.status, retainedIssue.reservation.status)
            assertEquals(issued.reservation.studentId, retainedIssue.reservation.studentId)
            circulation.complete(reservationId)
            assertEquals(
                UpdateStudentAccountResult.UPDATED,
                update.execute(reset, reset.copy(status = AccountStatus.REJECTED), null),
            )
            val closed = assertNotNull(update.find("renamed"))
            assertEquals(AccountStatus.REJECTED, closed.status)
            assertEquals(
                UpdateStudentAccountResult.UPDATED,
                update.execute(closed, closed.copy(status = AccountStatus.ACTIVE), null),
            )
        }
    }
}
