package ru.bookio.presentation.mapper

import kotlinx.serialization.json.*
import ru.bookio.application.books.BookDetail
import ru.bookio.application.books.BookPatch
import ru.bookio.application.books.TextChange
import ru.bookio.domain.model.Book
import ru.bookio.domain.model.BookFields
import ru.bookio.domain.model.CatalogPage
import ru.bookio.domain.model.Genre
import ru.bookio.presentation.dto.*
import ru.bookio.presentation.routes.PUBLIC_COVERS_PATH
import ru.bookio.presentation.routes.invalidRequest

internal fun <T, R> CatalogPage<T>.toDto(map: (T) -> R) =
    CatalogPageDto(items.map(map), total, page.limit, page.offset)

internal fun Genre.toDto() = GenreDto(id.toString(), name)

internal fun Book.toSummaryDto(publicOrigin: String) = BookSummaryDto(
    id = id.toString(),
    title = fields.title,
    authors = fields.authors,
    genres = fields.genres,
    totalCopies = fields.totalCopies,
    acceptingReservations = fields.acceptingReservations,
    coverUrl = coverUrl(coverKey, publicOrigin),
    availableCopies = availableCopies,
    reservedCopies = occupancy.reserved,
    borrowedCopies = occupancy.borrowed,
    averageRating = rating.average,
    reviewCount = rating.count,
)

internal fun BookDetail.toDto(publicOrigin: String) = book.toDetailDto(publicOrigin, isFavorite, canReview, myReview?.toDto())

internal fun Book.toDetailDto(
    publicOrigin: String,
    isFavorite: Boolean = false,
    canReview: Boolean = false,
    myReview: ReviewDto? = null,
) = BookDetailDto(
    id = id.toString(),
    title = fields.title,
    authors = fields.authors,
    genres = fields.genres,
    totalCopies = fields.totalCopies,
    acceptingReservations = fields.acceptingReservations,
    coverUrl = coverUrl(coverKey, publicOrigin),
    availableCopies = availableCopies,
    reservedCopies = occupancy.reserved,
    borrowedCopies = occupancy.borrowed,
    series = fields.series,
    description = fields.description,
    publisher = fields.publisher,
    publicationYear = fields.publicationYear,
    isbn = fields.isbn,
    archivedAt = archivedAt?.toString(),
    createdAt = createdAt.toString(),
    updatedAt = updatedAt.toString(),
    averageRating = rating.average,
    reviewCount = rating.count,
    isFavorite = isFavorite,
    canReview = canReview,
    myReview = myReview,
)

internal fun coverUrl(key: String?, publicOrigin: String) = key?.let { "$publicOrigin$PUBLIC_COVERS_PATH/$it" }

internal fun JsonObject.toBookFields(): BookFields {
    val input = toBookPatch()
    return BookFields(
        title = input.title ?: invalidRequest(),
        authors = input.authors ?: invalidRequest(),
        genres = input.genres ?: invalidRequest(),
        publisher = input.publisher ?: invalidRequest(),
        publicationYear = input.publicationYear ?: invalidRequest(),
        totalCopies = input.totalCopies ?: invalidRequest(),
        acceptingReservations = input.acceptingReservations ?: invalidRequest(),
        series = input.series?.value,
        description = input.description?.value,
        isbn = input.isbn?.value,
    )
}

private val bookFields = setOf(
    "title", "authors", "genres", "publisher", "publicationYear", "totalCopies",
    "acceptingReservations", "series", "description", "isbn",
)

internal fun JsonObject.toBookPatch(): BookPatch {
    if (isEmpty() || keys.any { it !in bookFields }) invalidRequest()
    return BookPatch(
        title = get("title")?.asText(),
        authors = get("authors")?.asNames(),
        genres = get("genres")?.asNames(),
        publisher = get("publisher")?.asText(),
        publicationYear = get("publicationYear")?.asInt(),
        totalCopies = get("totalCopies")?.asInt(),
        acceptingReservations = get("acceptingReservations")?.asBoolean(),
        series = get("series")?.asTextChange(),
        description = get("description")?.asTextChange(),
        isbn = get("isbn")?.asTextChange(),
    )
}

internal fun JsonElement.asText() =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalidRequest()

private fun JsonElement.asNames() =
    (this as? JsonArray)?.map { it.asText() } ?: invalidRequest()

internal fun JsonElement.asInt() =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalidRequest()

private fun JsonElement.asBoolean() =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBooleanStrictOrNull() ?: invalidRequest()

private fun JsonElement.asTextChange() = TextChange(if (this == JsonNull) null else asText())
