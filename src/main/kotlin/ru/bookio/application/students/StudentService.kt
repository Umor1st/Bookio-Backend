package ru.bookio.application.students

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.bookio.application.auth.AuthInputRules
import ru.bookio.domain.error.StudentError
import ru.bookio.domain.error.StudentErrorCode
import ru.bookio.domain.model.AccountStatus
import ru.bookio.domain.model.Student
import ru.bookio.domain.model.StudentPage
import ru.bookio.domain.model.StudentQuery
import ru.bookio.domain.repository.StudentRepository

enum class StudentApprovalDecision(val status: AccountStatus) {
    APPROVE(AccountStatus.ACTIVE),
    REJECT(AccountStatus.REJECTED),
}

data class MiddleNameChange(val value: String?)

data class StudentPatch(
    val lastName: String?,
    val firstName: String?,
    val middleName: MiddleNameChange?,
    val grade: Int?,
    val classLetter: String?,
)

internal fun StudentPatch.validated(): StudentPatch {
    grade?.let(AuthInputRules::requireGrade)
    return copy(
        lastName = lastName?.let(AuthInputRules::name),
        firstName = firstName?.let(AuthInputRules::name),
        middleName = middleName?.let { MiddleNameChange(AuthInputRules.middleName(it.value)) },
        classLetter = classLetter?.let { AuthInputRules.field(it, 5) },
    )
}

class StudentService(private val repository: StudentRepository, private val clock: Clock) {
    private val dbDispatcher = Dispatchers.IO.limitedParallelism(5)

    suspend fun list(query: StudentQuery): StudentPage = withContext(dbDispatcher) {
        if (query.page.limit !in 1..100 || query.page.offset < 0) AuthInputRules.invalid()
        query.grade?.let(AuthInputRules::requireGrade)
        val letter = query.classLetter?.let {
            if (it.codePointCount(0, it.length) !in 1..5) AuthInputRules.invalid()
            it.trim().ifEmpty { AuthInputRules.invalid() }
        }
        repository.listStudents(query.copy(classLetter = letter), clock.instant())
    }

    suspend fun get(id: UUID): Student = withContext(dbDispatcher) {
        repository.transaction {
            repository.findStudent(id, clock.instant()) ?: throw StudentError(StudentErrorCode.STUDENT_NOT_FOUND)
        }
    }

    suspend fun update(id: UUID, patch: StudentPatch): Student = withContext(dbDispatcher) {
        if (patch.lastName == null && patch.firstName == null && patch.middleName == null &&
            patch.grade == null && patch.classLetter == null
        ) AuthInputRules.invalid()
        val changes = patch.validated()
        repository.transaction {
            val student = repository.findStudent(id, clock.instant(), lock = true)
                ?: throw StudentError(StudentErrorCode.STUDENT_NOT_FOUND)
            val updated = student.copy(
                lastName = changes.lastName ?: student.lastName,
                firstName = changes.firstName ?: student.firstName,
                middleName = if (changes.middleName == null) student.middleName else changes.middleName.value,
                grade = changes.grade ?: student.grade,
                classLetter = changes.classLetter ?: student.classLetter,
            )
            repository.updateStudentProfile(updated, clock.instant())
            updated
        }
    }

    suspend fun decide(id: UUID, decision: StudentApprovalDecision): Student = withContext(dbDispatcher) {
        repository.transaction {
            val student = repository.findStudent(id, clock.instant(), lock = true)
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
