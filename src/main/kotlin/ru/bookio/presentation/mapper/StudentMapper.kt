package ru.bookio.presentation.mapper

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import ru.bookio.application.students.MiddleNameChange
import ru.bookio.application.students.StudentPatch
import ru.bookio.domain.model.Role
import ru.bookio.domain.model.Student
import ru.bookio.domain.model.StudentPage
import ru.bookio.presentation.dto.StudentDto
import ru.bookio.presentation.dto.StudentListResponse
import ru.bookio.presentation.routes.invalidRequest

internal fun Student.toDto() = StudentDto(
    id.toString(), login, lastName, firstName, middleName, grade, classLetter, Role.STUDENT.name, status.name, hasOverdue,
)

internal fun StudentPage.toDto() = StudentListResponse(items.map { it.toDto() }, total, limit, offset)

private val studentProfileFields = setOf("lastName", "firstName", "middleName", "grade", "classLetter")

internal fun JsonObject.toStudentPatch(): StudentPatch {
    if (keys.any { it !in studentProfileFields }) invalidRequest()
    return StudentPatch(
        lastName = get("lastName")?.asText(),
        firstName = get("firstName")?.asText(),
        middleName = get("middleName")?.let { MiddleNameChange(if (it == JsonNull) null else it.asText()) },
        grade = get("grade")?.asInt(),
        classLetter = get("classLetter")?.asText(),
    )
}
