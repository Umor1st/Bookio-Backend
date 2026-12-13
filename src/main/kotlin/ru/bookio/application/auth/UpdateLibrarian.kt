package ru.bookio.application.auth

import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.repository.LibrarianRepository
import ru.bookio.domain.model.User
import ru.bookio.domain.service.PasswordHasher
import java.time.Clock

enum class UpdateLibrarianResult {
    UPDATED,
    NO_CHANGES,
    NOT_FOUND,
    LOGIN_IN_USE,
    ACCOUNT_CHANGED,
}

class UpdateLibrarian(
    private val repository: LibrarianRepository,
    private val passwords: PasswordHasher,
    private val clock: Clock,
) {
    fun find(): User? = repository.transaction { repository.findLibrarianForUpdate() }

    fun preview(librarian: User, newLogin: String?, newLastName: String?, newFirstName: String?, newMiddleName: String?): User =
        librarian.copy(
            login = newLogin?.let(AuthInputRules::login) ?: librarian.login,
            lastName = newLastName?.let(AuthInputRules::name) ?: librarian.lastName,
            firstName = newFirstName?.let(AuthInputRules::name) ?: librarian.firstName,
            middleName = if (newMiddleName == null) librarian.middleName else AuthInputRules.middleName(newMiddleName),
        )

    fun execute(
        newLogin: String?, newPassword: String?,
        newLastName: String? = null, newFirstName: String? = null, newMiddleName: String? = null,
        original: User? = null,
    ): UpdateLibrarianResult {
        val passwordHash = newPassword?.let {
            AuthInputRules.password(it)
            passwords.hash(it)
        }
        return try {
            repository.transaction {
                val librarian = repository.findLibrarianForUpdate() ?: return@transaction UpdateLibrarianResult.NOT_FOUND
                if (original != null && original != librarian) return@transaction UpdateLibrarianResult.ACCOUNT_CHANGED
                val updated = preview(librarian, newLogin, newLastName, newFirstName, newMiddleName)
                if (passwordHash == null && updated == librarian) return@transaction UpdateLibrarianResult.NO_CHANGES
                if (updated.login != librarian.login && repository.findUser(updated.login, lock = false) != null) {
                    return@transaction UpdateLibrarianResult.LOGIN_IN_USE
                }

                val now = clock.instant()
                repository.updateLibrarian(updated.copy(passwordHash = passwordHash ?: librarian.passwordHash), now)
                if (passwordHash != null) repository.revokeUserSessions(librarian.id, now)
                UpdateLibrarianResult.UPDATED
            }
        } catch (error: AuthError) {
            if (error.code != AuthErrorCode.LOGIN_ALREADY_EXISTS) throw error
            UpdateLibrarianResult.LOGIN_IN_USE
        }
    }
}
