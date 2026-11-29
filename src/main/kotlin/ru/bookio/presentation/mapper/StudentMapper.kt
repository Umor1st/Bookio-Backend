package ru.bookio.presentation.mapper

import ru.bookio.domain.model.Role
import ru.bookio.domain.model.Student
import ru.bookio.domain.model.StudentPage
import ru.bookio.presentation.dto.StudentDto
import ru.bookio.presentation.dto.StudentListResponse

internal fun Student.toDto() = StudentDto(
    id.toString(), login, lastName, firstName, middleName, grade, classLetter, Role.STUDENT.name, status.name, hasOverdue,
)

internal fun StudentPage.toDto() = StudentListResponse(items.map { it.toDto() }, total, limit, offset)
