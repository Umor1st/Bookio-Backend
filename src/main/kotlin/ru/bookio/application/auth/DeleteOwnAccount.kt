package ru.bookio.application.auth

import java.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode.*
import ru.bookio.domain.model.Role
import ru.bookio.domain.repository.AccountDeletionRepository
import ru.bookio.domain.repository.BookRepository
import ru.bookio.domain.repository.ReservationRepository
import ru.bookio.domain.service.PasswordHasher
import ru.bookio.domain.service.Tokens

class DeleteOwnAccount(
    private val accounts: AccountDeletionRepository,
    private val books: BookRepository,
    private val reservations: ReservationRepository,
    private val passwords: PasswordHasher,
    private val tokens: Tokens,
    private val clock: Clock,
) {
    private val databaseDispatcher = Dispatchers.IO.limitedParallelism(5)
    private val passwordDispatcher = Dispatchers.Default.limitedParallelism(2)

    suspend fun execute(token: String, readPassword: suspend () -> String) {
        val hash = tokens.hash(token)
        val candidate = withContext(databaseDispatcher) {
            accounts.transaction { accounts.findSessionUser(hash, clock.instant()) }
        } ?: throw AuthError(INVALID_SESSION)
        if (candidate.role != Role.STUDENT) throw AuthError(FORBIDDEN)
        val password = readPassword()
        AuthInputRules.password(password)
        if (!withContext(passwordDispatcher) { passwords.verify(password, candidate.passwordHash) }) {
            throw AuthError(INVALID_CREDENTIALS)
        }

        withContext(databaseDispatcher) {
            accounts.transaction {
                val student = accounts.findUser(candidate.login, lock = true)
                    ?.takeIf { it.id == candidate.id } ?: throw AuthError(INVALID_SESSION)
                val reservationBooks = reservations.findBooksWithActiveReservations(student.id)
                // Other operations lock one book at a time. Concurrent deletions lock shared books in the same order.
                val bookIds = (reservationBooks + accounts.findReviewedBookIds(student.id)).toSortedSet()
                bookIds.forEach { check(books.lock(it)) }
                accounts.lockSession(hash)
                val now = clock.instant()
                val current = accounts.findSessionUser(hash, now)
                    ?.takeIf { it.id == student.id } ?: throw AuthError(INVALID_SESSION)
                if (current.role != Role.STUDENT) throw AuthError(FORBIDDEN)
                // BCrypt ran before acquiring locks. Its result applies only to the same current hash.
                if (current.passwordHash != candidate.passwordHash) throw AuthError(INVALID_CREDENTIALS)
                if (reservations.hasEffectiveActiveReservations(student.id, now)) {
                    throw AuthError(ACCOUNT_HAS_ACTIVE_RESERVATIONS)
                }
                reservationBooks.forEach { books.expirePickupReservations(it, now, student.id) }
                reservations.clearRejectionReasons(student.id)
                accounts.eraseStudentAccount(student.id, now)
            }
        }
    }
}
