package ru.bookio.presentation.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class CatalogPageDto<T>(val items: List<T>, val total: Long, val limit: Int, val offset: Int)

@Serializable
data class GenreDto(val id: String, val name: String)

@Serializable
data class BookSummaryDto(
    val id: String,
    val title: String,
    val authors: List<String>,
    val genres: List<String>,
    val totalCopies: Int,
    val acceptingReservations: Boolean,
    val availableCopies: Int,
    val reservedCopies: Int = 0,
    val borrowedCopies: Int = 0,
    val coverUrl: String? = null,
    val averageRating: Double? = null,
    val reviewCount: Int = 0,
)

@Serializable
data class BookDetailDto(
    val id: String,
    val title: String,
    val authors: List<String>,
    val genres: List<String>,
    val totalCopies: Int,
    val acceptingReservations: Boolean,
    val availableCopies: Int,
    val series: String?,
    val description: String?,
    val publisher: String,
    val publicationYear: Int,
    val isbn: String?,
    val archivedAt: String?,
    val createdAt: String,
    val updatedAt: String,
    val reservedCopies: Int = 0,
    val borrowedCopies: Int = 0,
    val coverUrl: String? = null,
    val averageRating: Double? = null,
    val reviewCount: Int = 0,
    val isFavorite: Boolean = false,
    val canReview: Boolean = false,
    val myReview: JsonObject? = null,
)
