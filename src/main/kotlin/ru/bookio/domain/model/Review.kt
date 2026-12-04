package ru.bookio.domain.model

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID

data class Review(
    val id: UUID,
    val bookId: UUID,
    val firstName: String,
    val lastName: String,
    val rating: Int,
    val text: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

data class BookRating(val sum: Long = 0, val count: Long = 0) {
    val average: Double?
        get() = if (count == 0L) null else BigDecimal.valueOf(sum)
            .divide(BigDecimal.valueOf(count), 1, RoundingMode.HALF_UP).toDouble()
}
