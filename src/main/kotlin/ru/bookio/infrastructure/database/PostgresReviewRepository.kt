package ru.bookio.infrastructure.database

import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.jdbc.*
import ru.bookio.domain.model.BookRating
import ru.bookio.domain.model.CatalogPage
import ru.bookio.domain.model.CatalogPageRequest
import ru.bookio.domain.model.Review
import ru.bookio.domain.repository.ReviewRepository

private object Reviews : Table("reviews") {
    val id = uuid("id")
    val studentId = uuid("student_id")
    val bookId = uuid("book_id")
    val rating = integer("rating")
    val body = text("text")
    val createdAt = timestampWithTimeZone("created_at")
    val updatedAt = timestampWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(id)
}

internal fun loadBookRatings(bookIds: List<Uuid>): Map<Uuid, BookRating> {
    val count = Reviews.id.count()
    val sum = Reviews.rating.castTo(LongColumnType()).sum()
    return Reviews.select(Reviews.bookId, sum, count).where { Reviews.bookId inList bookIds }
        .groupBy(Reviews.bookId)
        .associate { it[Reviews.bookId] to BookRating(checkNotNull(it[sum]), it[count]) }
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
        firstName = row[Users.firstName],
        lastName = row[Users.lastName],
        rating = row[Reviews.rating],
        text = row[Reviews.body],
        createdAt = row[Reviews.createdAt].toInstant(),
        updatedAt = row[Reviews.updatedAt].toInstant(),
    )
}
