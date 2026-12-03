package ru.bookio.domain.model

import java.util.UUID

data class Student(
    val id: UUID,
    val login: String,
    val lastName: String,
    val firstName: String,
    val middleName: String?,
    val grade: Int,
    val classLetter: String,
    val status: AccountStatus,
    val hasOverdue: Boolean,
)

data class StudentPage(val items: List<Student>, val total: Long, val limit: Int, val offset: Int)

data class StudentQuery(
    val status: AccountStatus?,
    val grade: Int?,
    val classLetter: String?,
    val overdueOnly: Boolean,
    val page: CatalogPageRequest,
)
