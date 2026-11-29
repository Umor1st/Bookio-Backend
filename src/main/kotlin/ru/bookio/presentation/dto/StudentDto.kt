package ru.bookio.presentation.dto

import kotlinx.serialization.Serializable

@Serializable
data class StudentDto(
    val id: String,
    val login: String,
    val lastName: String,
    val firstName: String,
    val middleName: String?,
    val grade: Int,
    val classLetter: String,
    val role: String,
    val status: String,
    val hasOverdue: Boolean,
)

@Serializable
data class StudentListResponse(val items: List<StudentDto>, val total: Long, val limit: Int, val offset: Int)

@Serializable
data class UpdateStudentStatusRequest(val status: String)
