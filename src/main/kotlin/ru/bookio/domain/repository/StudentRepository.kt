package ru.bookio.domain.repository

import java.time.Instant
import java.util.UUID
import ru.bookio.domain.model.AccountStatus
import ru.bookio.domain.model.Student
import ru.bookio.domain.model.StudentPage
import ru.bookio.domain.model.StudentQuery

interface StudentRepository {
    fun <T> transaction(block: () -> T): T
    fun listStudents(query: StudentQuery, now: Instant): StudentPage
    fun findStudent(id: UUID, now: Instant, lock: Boolean = false): Student?
    fun updateStudentProfile(student: Student, now: Instant)
    fun updateStudentStatus(id: UUID, status: AccountStatus, now: Instant)
}
