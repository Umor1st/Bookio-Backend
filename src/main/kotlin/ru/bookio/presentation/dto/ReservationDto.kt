package ru.bookio.presentation.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
internal data class BookBriefDto(
    val id: String,
    val title: String,
    val authors: List<String>,
    val coverUrl: String?,
    val archived: Boolean,
)

@Serializable
internal data class StudentBriefDto(
    val id: String,
    val lastName: String,
    val firstName: String,
    val middleName: String?,
    val grade: Int,
    val classLetter: String,
)

@Serializable
internal data class StudentReservationDto(
    val id: String,
    val bookId: String,
    val status: String,
    val requestedDurationDays: Int,
    val approvedDurationDays: Int?,
    val createdAt: String,
    val approvedAt: String?,
    val pickupDeadlineAt: String?,
    val issuedAt: String?,
    val dueAt: String?,
    val closedAt: String?,
    val closeReason: String?,
    val book: BookBriefDto,
    val rejectionReason: String?,
    val isFavorite: Boolean = false,
    val hasMyReview: Boolean = false,
)

@Serializable
internal data class LibrarianReservationDto(
    val id: String,
    val bookId: String,
    val status: String,
    val requestedDurationDays: Int,
    val approvedDurationDays: Int?,
    val createdAt: String,
    val approvedAt: String?,
    val pickupDeadlineAt: String?,
    val issuedAt: String?,
    val dueAt: String?,
    val closedAt: String?,
    val closeReason: String?,
    val book: BookBriefDto,
    val rejectionReason: String?,
    val student: JsonObject,
)
