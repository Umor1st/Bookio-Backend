package ru.bookio.application.students

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.bookio.domain.error.StudentError
import ru.bookio.domain.error.StudentErrorCode
import ru.bookio.domain.model.AccountStatus
import ru.bookio.domain.model.Student
import ru.bookio.domain.model.StudentPage
import ru.bookio.domain.repository.StudentRepository

enum class StudentApprovalDecision(val status: AccountStatus) {
    APPROVE(AccountStatus.ACTIVE),
    REJECT(AccountStatus.REJECTED),
}

class StudentService(private val repository: StudentRepository, private val clock: Clock) {
    private val dbDispatcher = Dispatchers.IO.limitedParallelism(5)

    suspend fun list(status: AccountStatus?, limit: Int, offset: Int): StudentPage =
        withContext(dbDispatcher) { repository.listStudents(status, limit, offset) }

    suspend fun decide(id: UUID, decision: StudentApprovalDecision): Student = withContext(dbDispatcher) {
        repository.transaction {
            val student = repository.findStudentForUpdate(id)
                ?: throw StudentError(StudentErrorCode.STUDENT_NOT_FOUND)
            when (student.status) {
                decision.status -> student
                AccountStatus.PENDING -> {
                    repository.updateStudentStatus(id, decision.status, clock.instant())
                    student.copy(status = decision.status)
                }
                else -> throw StudentError(StudentErrorCode.INVALID_ACCOUNT_STATE)
            }
        }
    }
}
