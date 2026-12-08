package ru.bookio.application.students

import java.time.Clock
import ru.bookio.application.auth.AuthInputRules
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.model.AccountStatus
import ru.bookio.domain.model.Role
import ru.bookio.domain.model.User
import ru.bookio.domain.repository.AuthRepository
import ru.bookio.domain.repository.BookRepository
import ru.bookio.domain.repository.ReservationRepository
import ru.bookio.domain.service.PasswordHasher

internal enum class UpdateStudentAccountResult {
    UPDATED,
    NO_CHANGES,
    ACCOUNT_CHANGED,
    LOGIN_IN_USE,
    ACTIVE_RESERVATIONS,
}

internal class UpdateStudentAccount(
    private val accounts: AuthRepository,
    private val books: BookRepository,
    private val reservations: ReservationRepository,
    private val passwords: PasswordHasher,
    private val clock: Clock,
) {
    fun find(login: String): User? {
        val normalized = AuthInputRules.login(login)
        return accounts.transaction { accounts.findUser(normalized)?.takeIf { it.role == Role.STUDENT } }
    }

    fun preview(student: User, profile: StudentPatch, login: String?, status: AccountStatus?): User {
        val changes = profile.validated()
        return student.copy(
            login = login?.let(AuthInputRules::login) ?: student.login,
            lastName = changes.lastName ?: student.lastName,
            firstName = changes.firstName ?: student.firstName,
            middleName = if (changes.middleName == null) student.middleName else changes.middleName.value,
            grade = changes.grade ?: student.grade,
            classLetter = changes.classLetter ?: student.classLetter,
            status = status ?: student.status,
        )
    }

    fun execute(original: User, updated: User, newPassword: String?): UpdateStudentAccountResult {
        check(original.role == Role.STUDENT && original.id == updated.id && updated.role == Role.STUDENT)
        if (original == updated && newPassword == null) return UpdateStudentAccountResult.NO_CHANGES
        val newHash = newPassword?.let {
            AuthInputRules.password(it)
            passwords.hash(it)
        }
        return try {
            accounts.transaction {
                val current = accounts.findUser(original.login, lock = true)
                if (current != original) return@transaction UpdateStudentAccountResult.ACCOUNT_CHANGED

                if (updated.login != original.login && accounts.findUser(updated.login) != null) {
                    return@transaction UpdateStudentAccountResult.LOGIN_IN_USE
                }
                if (original.status == AccountStatus.ACTIVE && updated.status != AccountStatus.ACTIVE) {
                    // Держим блокировку ученика против новых заявок и ждём завершения операций выдачи.
                    reservations.findBooksWithActiveReservations(original.id).toSortedSet()
                        .forEach { check(books.lock(it)) }
                    if (reservations.hasEffectiveActiveReservations(original.id, clock.instant())) {
                        return@transaction UpdateStudentAccountResult.ACTIVE_RESERVATIONS
                    }
                }

                val now = clock.instant()
                accounts.saveUser(updated.copy(passwordHash = newHash ?: original.passwordHash), now, existing = true)
                if (newHash != null) accounts.revokeUserSessions(original.id, now)
                UpdateStudentAccountResult.UPDATED
            }
        } catch (error: AuthError) {
            if (error.code != AuthErrorCode.LOGIN_ALREADY_EXISTS) throw error
            UpdateStudentAccountResult.LOGIN_IN_USE
        }
    }
}
