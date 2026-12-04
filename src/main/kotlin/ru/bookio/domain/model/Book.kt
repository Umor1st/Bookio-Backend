package ru.bookio.domain.model

import java.time.Instant
import java.util.UUID

data class BookFields(
    val title: String,
    val authors: List<String>,
    val genres: List<String>,
    val publisher: String,
    val publicationYear: Int,
    val totalCopies: Int,
    val acceptingReservations: Boolean,
    val series: String? = null,
    val description: String? = null,
    val isbn: String? = null,
)

data class Book(
    val id: UUID,
    val fields: BookFields,
    val createdAt: Instant,
    val updatedAt: Instant,
    val archivedAt: Instant? = null,
    val coverKey: String? = null,
    val occupancy: BookOccupancy = BookOccupancy(),
    val rating: BookRating = BookRating(),
) {
    val availableCopies: Int get() = fields.totalCopies - occupancy.committed
}

data class Genre(val id: UUID, val name: String)

enum class BookSort { DEFAULT, RATING_ASC, RATING_DESC }

data class CatalogPageRequest(val limit: Int, val offset: Int)

data class BookQuery(
    val page: CatalogPageRequest,
    val archived: Boolean,
    val sort: BookSort,
    val search: String?,
    val genreIds: Set<UUID>,
    val author: String?,
    val year: Int?,
    val publisher: String?,
)

data class CatalogPage<T>(val items: List<T>, val total: Long, val page: CatalogPageRequest)
