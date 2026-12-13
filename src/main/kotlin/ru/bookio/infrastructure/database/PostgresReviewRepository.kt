package ru.bookio.infrastructure.database

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import ru.bookio.domain.model.BookRating
import ru.bookio.domain.model.CatalogPage
import ru.bookio.domain.model.CatalogPageRequest
import ru.bookio.domain.model.Review
import ru.bookio.domain.repository.ReviewRepository
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneOffset
import java.util.*
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

internal object Reviews : Table("reviews") {
    val id = uuid("id")
    val studentId = uuid("student_id")
    val bookId = uuid("book_id")
    val rating = integer("rating")
    val body = text("text")
    val createdAt = timestampWithTimeZone("created_at")
    val updatedAt = timestampWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(id)
}

private val reviewCount = Reviews.id.count()
private val ratingSum = Reviews.rating.castTo(LongColumnType()).sum()

internal fun loadBookRatings(bookIds: List<Uuid>): Map<Uuid, BookRating> =
    Reviews.select(Reviews.bookId, ratingSum, reviewCount).where { Reviews.bookId inList bookIds }
        .groupBy(Reviews.bookId)
        .associate { it[Reviews.bookId] to BookRating(checkNotNull(it[ratingSum]), it[reviewCount]) }

internal fun bookRatingOrderKey(bookId: Column<Uuid>): Expression<BigDecimal?> {
    val decimal = DecimalColumnType(60, 40)
    val average = ratingSum.castTo(decimal) / reviewCount.castTo(decimal)
    val rating = Reviews.select(average).where { Reviews.bookId eq bookId }.groupBy(Reviews.bookId)
    return wrapAsExpression(rating)
}

class PostgresReviewRepository : ReviewRepository {
    override fun list(bookId: UUID, page: CatalogPageRequest): CatalogPage<Review> {
        val matches = reviewRows().where { Reviews.bookId eq bookId.toKotlinUuid() }
        val total = matches.count()
        val items = matches.orderBy(Reviews.createdAt to SortOrder.DESC, Reviews.id to SortOrder.ASC)
            .limit(page.limit).offset(page.offset.toLong()).map(::toReview)
        return CatalogPage(items, total, page)
    }

    override fun find(studentId: UUID, bookId: UUID): Review? =
        reviewRows().where { ownedReview(studentId, bookId) }.singleOrNull()?.let(::toReview)

    override fun findBookIds(studentId: UUID, bookIds: Collection<UUID>): Set<UUID> {
        if (bookIds.isEmpty()) return emptySet()
        return Reviews.select(Reviews.bookId).where {
            (Reviews.studentId eq studentId.toKotlinUuid()) and (Reviews.bookId inList bookIds.map(UUID::toKotlinUuid))
        }.mapTo(mutableSetOf()) { it[Reviews.bookId].toJavaUuid() }
    }

    override fun insert(studentId: UUID, bookId: UUID, rating: Int, text: String, now: Instant) {
        Reviews.insert {
            it[id] = Uuid.random()
            it[Reviews.studentId] = studentId.toKotlinUuid()
            it[Reviews.bookId] = bookId.toKotlinUuid()
            it[Reviews.rating] = rating
            it[body] = text
            it[createdAt] = now.atOffset(ZoneOffset.UTC)
            it[updatedAt] = now.atOffset(ZoneOffset.UTC)
        }
    }

    override fun update(id: UUID, rating: Int, text: String, now: Instant) {
        check(Reviews.update({ Reviews.id eq id.toKotlinUuid() }) {
            it[Reviews.rating] = rating
            it[body] = text
            it[updatedAt] = now.atOffset(ZoneOffset.UTC)
        } == 1)
    }

    override fun delete(studentId: UUID, bookId: UUID) {
        Reviews.deleteWhere { ownedReview(studentId, bookId) }
    }

    override fun rating(bookId: UUID): BookRating =
        loadBookRatings(listOf(bookId.toKotlinUuid())).values.singleOrNull() ?: BookRating()

    private fun ownedReview(studentId: UUID, bookId: UUID): Op<Boolean> =
        (Reviews.studentId eq studentId.toKotlinUuid()) and (Reviews.bookId eq bookId.toKotlinUuid())

    private fun reviewRows() = Reviews.join(Users, JoinType.INNER, Reviews.studentId, Users.id)
        .select(
            Reviews.id, Reviews.bookId, Reviews.rating, Reviews.body, Reviews.createdAt, Reviews.updatedAt,
            Users.firstName, Users.lastName,
        )

    private fun toReview(row: ResultRow) = Review(
        id = row[Reviews.id].toJavaUuid(),
        bookId = row[Reviews.bookId].toJavaUuid(),
        firstName = checkNotNull(row[Users.firstName]),
        lastName = checkNotNull(row[Users.lastName]),
        rating = row[Reviews.rating],
        text = row[Reviews.body],
        createdAt = row[Reviews.createdAt].toInstant(),
        updatedAt = row[Reviews.updatedAt].toInstant(),
    )
}
