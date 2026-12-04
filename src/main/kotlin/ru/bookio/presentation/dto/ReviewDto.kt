package ru.bookio.presentation.dto

import kotlinx.serialization.Serializable

@Serializable
data class ReviewDto(
    val id: String,
    val author: String,
    val bookId: String,
    val rating: Int,
    val text: String,
    val createdAt: String,
    val updatedAt: String,
)

@Serializable
data class ReviewResultDto(val myReview: ReviewDto?, val averageRating: Double?, val reviewCount: Long)
