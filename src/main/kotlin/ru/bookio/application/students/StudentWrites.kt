package ru.bookio.application.students

import java.time.Instant
import java.util.UUID
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.model.AccountStatus
import ru.bookio.domain.repository.StudentRepository

internal fun StudentRepository.requireActiveForUpdate(id: UUID, now: Instant) {
    val student = findStudent(id, now, lock = true) ?: throw AuthError(AuthErrorCode.INVALID_SESSION)
    if (student.status != AccountStatus.ACTIVE) throw AuthError(AuthErrorCode.ACCOUNT_NOT_APPROVED)
}
