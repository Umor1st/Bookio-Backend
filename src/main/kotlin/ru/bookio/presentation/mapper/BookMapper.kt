package ru.bookio.presentation.mapper

import kotlinx.serialization.json.*
import ru.bookio.application.books.BookPatch
import ru.bookio.application.books.TextChange
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.model.Book
import ru.bookio.domain.model.BookFields
import ru.bookio.domain.model.CatalogPage
import ru.bookio.domain.model.Genre
import ru.bookio.presentation.dto.*
import ru.bookio.presentation.routes.PUBLIC_COVERS_PATH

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
    coverUrl = coverUrl(publicOrigin),
    availableCopies = fields.totalCopies,
)

internal fun Book.toDetailDto(publicOrigin: String) = BookDetailDto(
    id = id.toString(),
    title = fields.title,
    authors = fields.authors,
    genres = fields.genres,
    totalCopies = fields.totalCopies,
    acceptingReservations = fields.acceptingReservations,
    coverUrl = coverUrl(publicOrigin),
    availableCopies = fields.totalCopies,
    series = fields.series,
    description = fields.description,
    publisher = fields.publisher,
    publicationYear = fields.publicationYear,
    isbn = fields.isbn,
    archivedAt = archivedAt?.toString(),
    createdAt = createdAt.toString(),
    updatedAt = updatedAt.toString(),
)

private fun Book.coverUrl(publicOrigin: String) = coverKey?.let { "$publicOrigin$PUBLIC_COVERS_PATH/$it" }

internal fun JsonObject.toBookFields(): BookFields {
    val input = toBookPatch()
    return BookFields(
        title = input.title ?: invalidBookRequest(),
        authors = input.authors ?: invalidBookRequest(),
        genres = input.genres ?: invalidBookRequest(),
        publisher = input.publisher ?: invalidBookRequest(),
        publicationYear = input.publicationYear ?: invalidBookRequest(),
        totalCopies = input.totalCopies ?: invalidBookRequest(),
        acceptingReservations = input.acceptingReservations ?: invalidBookRequest(),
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
    if (isEmpty() || keys.any { it !in bookFields }) invalidBookRequest()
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

private fun JsonElement.asText() =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalidBookRequest()

private fun JsonElement.asNames() =
    (this as? JsonArray)?.map { it.asText() } ?: invalidBookRequest()

private fun JsonElement.asInt() =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalidBookRequest()

private fun JsonElement.asBoolean() =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBooleanStrictOrNull() ?: invalidBookRequest()

private fun JsonElement.asTextChange() = TextChange(if (this == JsonNull) null else asText())

internal fun invalidBookRequest(): Nothing = throw AuthError(AuthErrorCode.INVALID_DATA)
