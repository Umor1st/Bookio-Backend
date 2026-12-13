package ru.bookio.infrastructure.database

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import ru.bookio.domain.model.Book
import ru.bookio.domain.model.CatalogPage
import ru.bookio.domain.model.CatalogPageRequest
import ru.bookio.domain.repository.FavoriteRepository
import java.time.Instant
import java.util.*
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

internal object Favorites : Table("favorites") {
    val studentId = uuid("student_id")
    val bookId = uuid("book_id")
    override val primaryKey = PrimaryKey(studentId, bookId)
}

class PostgresFavoriteRepository(private val books: PostgresBookRepository) : FavoriteRepository {
    override fun list(studentId: UUID, page: CatalogPageRequest, now: Instant): CatalogPage<Book> {
        val matches = Books.join(Favorites, JoinType.INNER, Books.id, Favorites.bookId)
            .select(Books.columns)
            .where { (Favorites.studentId eq studentId.toKotlinUuid()) and Books.archivedAt.isNull() }
        val total = matches.count()
        val rows = matches.orderBy(Books.createdAt to SortOrder.DESC, Books.id to SortOrder.ASC)
            .limit(page.limit).offset(page.offset.toLong()).toList()
        return CatalogPage(books.loadBooks(rows, now), total, page)
    }

    override fun findBookIds(studentId: UUID, bookIds: Collection<UUID>): Set<UUID> {
        if (bookIds.isEmpty()) return emptySet()
        return Favorites.select(Favorites.bookId).where {
            (Favorites.studentId eq studentId.toKotlinUuid()) and (Favorites.bookId inList bookIds.map(UUID::toKotlinUuid))
        }.mapTo(mutableSetOf()) { it[Favorites.bookId].toJavaUuid() }
    }

    override fun add(studentId: UUID, bookId: UUID) {
        Favorites.insertIgnore {
            it[Favorites.studentId] = studentId.toKotlinUuid()
            it[Favorites.bookId] = bookId.toKotlinUuid()
        }
    }

    override fun remove(studentId: UUID, bookId: UUID) {
        Favorites.deleteWhere {
            (Favorites.studentId eq studentId.toKotlinUuid()) and (Favorites.bookId eq bookId.toKotlinUuid())
        }
    }
}
