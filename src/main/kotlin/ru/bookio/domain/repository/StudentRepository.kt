package ru.bookio.domain.repository

import java.time.Instant
import java.util.UUID
import ru.bookio.domain.model.AccountStatus
import ru.bookio.domain.model.Student
import ru.bookio.domain.model.StudentPage

interface StudentRepository {
    fun <T> transaction(block: () -> T): T
    fun listStudents(status: AccountStatus?, limit: Int, offset: Int): StudentPage
    fun findStudentForUpdate(id: UUID): Student?
    fun updateStudentStatus(id: UUID, status: AccountStatus, now: Instant)
}
