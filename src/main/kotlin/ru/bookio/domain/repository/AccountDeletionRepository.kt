package ru.bookio.domain.repository

import java.time.Instant
import java.util.UUID

interface AccountDeletionRepository : AuthRepository {
    fun lockSession(hash: String)
    fun findReviewedBookIds(studentId: UUID): List<UUID>
    fun eraseStudentAccount(studentId: UUID, now: Instant)
}
