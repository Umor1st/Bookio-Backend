package ru.bookio.application.books

import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.model.BookFields

internal fun invalidBookData(): Nothing = throw AuthError(AuthErrorCode.INVALID_DATA)

// A change may carry null explicitly for the three nullable text fields.
data class TextChange(val value: String?)

data class BookPatch(
    val title: String? = null,
    val authors: List<String>? = null,
    val genres: List<String>? = null,
    val publisher: String? = null,
    val publicationYear: Int? = null,
    val totalCopies: Int? = null,
    val acceptingReservations: Boolean? = null,
    val series: TextChange? = null,
    val description: TextChange? = null,
    val isbn: TextChange? = null,
) {
    internal fun normalized(): BookPatch {
        if (this == BookPatch()) invalidBookData()
        return copy(
            title = title?.let { requiredText(it, 255) },
            authors = authors?.let { names(it, 200) },
            genres = genres?.let(::genreNames),
            publisher = publisher?.let { requiredText(it, 200) },
            publicationYear = publicationYear?.let(::validYear),
            totalCopies = totalCopies?.let(::validTotalCopies),
            series = series?.let { TextChange(optionalText(it.value, 200)) },
            description = description?.let { TextChange(optionalText(it.value, 5000)) },
            isbn = isbn?.let { TextChange(normalizeIsbn(it.value)) },
        )
    }

    internal fun applyTo(existing: BookFields) = BookFields(
        title = title ?: existing.title,
        authors = authors ?: existing.authors,
        genres = genres ?: existing.genres,
        publisher = publisher ?: existing.publisher,
        publicationYear = publicationYear ?: existing.publicationYear,
        totalCopies = totalCopies ?: existing.totalCopies,
        acceptingReservations = acceptingReservations ?: existing.acceptingReservations,
        series = if (series == null) existing.series else series.value,
        description = if (description == null) existing.description else description.value,
        isbn = if (isbn == null) existing.isbn else isbn.value,
    )
}

internal fun BookFields.normalized() = copy(
    title = requiredText(title, 255),
    authors = names(authors, 200),
    genres = genreNames(genres),
    publisher = requiredText(publisher, 200),
    publicationYear = validYear(publicationYear),
    totalCopies = validTotalCopies(totalCopies),
    series = optionalText(series, 200),
    description = optionalText(description, 5000),
    isbn = normalizeIsbn(isbn),
)

internal fun validYear(value: Int) = value.also { if (it !in 1..2100) invalidBookData() }

private fun validTotalCopies(value: Int) = value.also { if (it < 0) invalidBookData() }

private fun genreNames(values: List<String>) =
    names(values, 80).also { if (it.size > 10) invalidBookData() }

private fun names(values: List<String>, max: Int): List<String> =
    values.map { requiredText(it, max) }.distinctBy { it.lowercase() }
        .ifEmpty { invalidBookData() }

private fun requiredText(value: String, max: Int) = optionalText(value, max) ?: invalidBookData()

private fun optionalText(value: String?, max: Int): String? =
    value?.trim()?.takeUnless { it.isEmpty() }?.also {
        if (it.codePointCount(0, it.length) > max || '\u0000' in it) invalidBookData()
    }

internal fun normalizeIsbn(value: String?): String? {
    val trimmed = optionalText(value, 32) ?: return null
    val compact = trimmed.filterNot { it.isWhitespace() || it == '-' }.uppercase()
    if (compact.matches(Regex("[0-9]{9}[0-9X]"))) {
        val sum = compact.withIndex().sumOf { (index, char) ->
            (10 - index) * (if (char == 'X') 10 else char.digitToInt())
        }
        if (sum % 11 != 0) invalidBookData()
        val prefix = "978" + compact.dropLast(1)
        return prefix + isbn13CheckDigit(prefix)
    }
    if (!compact.matches(Regex("(978|979)[0-9]{10}")) ||
        isbn13CheckDigit(compact.dropLast(1)) != compact.last().digitToInt()
    ) invalidBookData()
    return compact
}

private fun isbn13CheckDigit(prefix: String): Int {
    val sum = prefix.withIndex().sumOf { (index, char) -> char.digitToInt() * (if (index % 2 == 0) 1 else 3) }
    return (10 - sum % 10) % 10
}
