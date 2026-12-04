package ru.bookio.presentation.mapper

import ru.bookio.application.reviews.ReviewResult
import ru.bookio.domain.model.Review
import ru.bookio.presentation.dto.ReviewDto
import ru.bookio.presentation.dto.ReviewResultDto

internal fun Review.toDto() = ReviewDto(
    id = id.toString(),
    author = "$firstName ${lastName.substring(0, lastName.offsetByCodePoints(0, 1))}.",
    bookId = bookId.toString(),
    rating = rating,
    text = text,
    createdAt = createdAt.toString(),
    updatedAt = updatedAt.toString(),
)

internal fun ReviewResult.toDto() = ReviewResultDto(myReview?.toDto(), rating.average, rating.count)
