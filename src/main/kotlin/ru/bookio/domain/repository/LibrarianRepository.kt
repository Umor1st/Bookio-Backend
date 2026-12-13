package ru.bookio.domain.repository

import ru.bookio.domain.model.User
import java.time.Instant
import java.util.*

interface LibrarianRepository {
    fun <T> transaction(block: () -> T): T
    fun findUser(login: String, lock: Boolean): User?
    fun librarianExists(): Boolean
    fun insertLibrarianIfAvailable(user: User, now: Instant): Boolean
    fun findLibrarianForUpdate(): User?
    fun updateLibrarianCredentials(userId: UUID, login: String, passwordHash: String, now: Instant)
    fun revokeUserSessions(userId: UUID, now: Instant)
}
