package ru.bookio.infrastructure.database

import java.sql.Connection
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.postgresql.util.PSQLException
import ru.bookio.domain.model.*
import ru.bookio.domain.repository.BookRepository
import ru.bookio.domain.repository.IsbnOwner
import ru.bookio.domain.repository.IsbnWriteConflict

internal object Books : Table("books") {
    val id = uuid("id")
    val title = varchar("title", 255)
    val publisher = varchar("publisher", 200)
    val publicationYear = integer("publication_year")
    val totalCopies = integer("total_copies")
    val acceptingReservations = bool("accepting_reservations")
    val series = varchar("series", 200).nullable()
    val description = text("description").nullable()
    val isbn = varchar("isbn", 13).nullable()
    val coverKey = text("cover_path").nullable()
    val createdAt = timestampWithTimeZone("created_at")
    val updatedAt = timestampWithTimeZone("updated_at")
    val archivedAt = timestampWithTimeZone("archived_at").nullable()
}

internal object BookAuthors : Table("book_authors") {
    val bookId = uuid("book_id")
    val position = integer("position")
    val name = varchar("name", 200)
}

private object Genres : Table("genres") {
    val id = uuid("id")
    val name = varchar("name", 80)
    val normalizedName = text("normalized_name")
}

private object BookGenres : Table("book_genres") {
    val bookId = uuid("book_id")
    val genreId = uuid("genre_id")
}

class PostgresBookRepository(private val database: Database) : BookRepository {
    override fun <T> transaction(readOnly: Boolean, block: () -> T): T =
        transaction(
            db = database,
            transactionIsolation = if (readOnly) Connection.TRANSACTION_REPEATABLE_READ else Connection.TRANSACTION_READ_COMMITTED,
            readOnly = readOnly,
        ) { block() }

    override fun listBooks(query: BookQuery, now: Instant): CatalogPage<Book> {
        val matches = Books.selectAll().where {
            if (query.archived) Books.archivedAt.isNotNull() else Books.archivedAt.isNull()
        }
        query.search?.let { search ->
            val authors = BookAuthors.select(BookAuthors.bookId).where { containsText(BookAuthors.name, search) }
            matches.andWhere { containsText(Books.title, search) or (Books.id inSubQuery authors) }
        }
        query.author?.let { author ->
            val authors = BookAuthors.select(BookAuthors.bookId)
                .where { BookAuthors.name.lowerCase() eq stringParam(author).lowerCase() }
            matches.andWhere { Books.id inSubQuery authors }
        }
        query.publisher?.let { publisher ->
            matches.andWhere { Books.publisher.lowerCase() eq stringParam(publisher).lowerCase() }
        }
        query.year?.let { year -> matches.andWhere { Books.publicationYear eq year } }
        if (query.genreIds.isNotEmpty()) {
            val selectedGenres = BookGenres.select(BookGenres.bookId)
                .where { BookGenres.genreId inList query.genreIds.map(UUID::toKotlinUuid) }
            matches.andWhere { Books.id inSubQuery selectedGenres }
        }
        val total = matches.count()
        val primaryOrder = when (query.sort) {
            BookSort.DEFAULT -> Books.createdAt to SortOrder.DESC
            BookSort.RATING_ASC -> bookRatingOrderKey(Books.id) to SortOrder.ASC_NULLS_LAST
            BookSort.RATING_DESC -> bookRatingOrderKey(Books.id) to SortOrder.DESC_NULLS_LAST
        }
        val rows = matches.orderBy(primaryOrder, Books.id to SortOrder.ASC).limit(query.page.limit)
            .offset(query.page.offset.toLong()).toList()
        return CatalogPage(loadBooks(rows, now), total, query.page)
    }

    override fun listGenres(page: CatalogPageRequest): CatalogPage<Genre> {
        val activeBooks = Books.select(Books.id).where { Books.archivedAt.isNull() }
        val activeGenres = BookGenres.select(BookGenres.genreId).where { BookGenres.bookId inSubQuery activeBooks }
        val matches = Genres.selectAll().where { Genres.id inSubQuery activeGenres }
        val total = matches.count()
        val items = matches.orderBy(Genres.normalizedName to SortOrder.ASC, Genres.id to SortOrder.ASC)
            .limit(page.limit).offset(page.offset.toLong())
            .map { Genre(it[Genres.id].toJavaUuid(), it[Genres.name]) }
        return CatalogPage(items, total, page)
    }

    override fun find(id: UUID, now: Instant): Book? =
        loadBooks(Books.selectAll().where { Books.id eq id.toKotlinUuid() }.toList(), now).singleOrNull()

    override fun isArchived(id: UUID): Boolean? =
        Books.select(Books.archivedAt).where { Books.id eq id.toKotlinUuid() }
            .singleOrNull()?.let { it[Books.archivedAt] != null }

    override fun lock(id: UUID): Boolean =
        Books.select(Books.id).where { Books.id eq id.toKotlinUuid() }.forUpdate().singleOrNull() != null

    override fun expirePickupReservations(id: UUID, now: Instant, studentId: UUID?) {
        val due = (Reservations.bookId eq id.toKotlinUuid()) and expiredPickup(now)
        val matches = if (studentId == null) due else due and (Reservations.studentId eq studentId.toKotlinUuid())
        Reservations.update({ matches }) {
            it[status] = ReservationStatus.COMPLETED
            it[closeReason] = CloseReason.PICKUP_EXPIRED
            it.update(closedAt, pickupDeadlineAt)
        }
    }

    override fun findIsbnOwner(isbn: String): IsbnOwner? =
        Books.select(Books.id, Books.archivedAt).where { Books.isbn eq isbn }.singleOrNull()
            ?.let { IsbnOwner(it[Books.id].toJavaUuid(), it[Books.archivedAt] != null) }

    override fun hasCover(key: String): Boolean =
        !Books.select(Books.id).where { Books.coverKey eq key }.empty()

    override fun insert(book: Book) {
        val id = book.id.toKotlinUuid()
        writeBookRow(book.fields.isbn) {
            Books.insert {
                it[Books.id] = id
                it[createdAt] = book.createdAt.atOffset(ZoneOffset.UTC)
                setFields(it, book)
            }
        }
        insertAuthors(id, book.fields.authors)
        insertGenres(id, book.fields.genres)
    }

    override fun update(book: Book, replaceAuthors: Boolean, replaceGenres: Boolean) {
        val id = book.id.toKotlinUuid()
        writeBookRow(book.fields.isbn) {
            check(Books.update({ Books.id eq id }) { setFields(it, book) } == 1)
        }
        if (replaceAuthors) {
            BookAuthors.deleteWhere { bookId eq id }
            insertAuthors(id, book.fields.authors)
        }
        if (replaceGenres) {
            BookGenres.deleteWhere { bookId eq id }
            insertGenres(id, book.fields.genres)
        }
    }

    private fun setFields(row: UpdateBuilder<*>, book: Book) {
        val fields = book.fields
        row[Books.title] = fields.title
        row[Books.publisher] = fields.publisher
        row[Books.publicationYear] = fields.publicationYear
        row[Books.totalCopies] = fields.totalCopies
        row[Books.acceptingReservations] = fields.acceptingReservations
        row[Books.series] = fields.series
        row[Books.description] = fields.description
        row[Books.isbn] = fields.isbn
        row[Books.coverKey] = book.coverKey
        row[Books.updatedAt] = book.updatedAt.atOffset(ZoneOffset.UTC)
        row[Books.archivedAt] = book.archivedAt?.atOffset(ZoneOffset.UTC)
    }

    private fun insertAuthors(id: Uuid, authors: List<String>) {
        BookAuthors.batchInsert(authors.withIndex()) { (position, name) ->
            this[BookAuthors.bookId] = id
            this[BookAuthors.position] = position
            this[BookAuthors.name] = name
        }
    }

    private fun insertGenres(id: Uuid, names: List<String>) {
        // Единый порядок вставки жанров предотвращает взаимную блокировку при параллельной записи.
        val genreIds = names.sortedBy { it.lowercase() }.map { name ->
            val normalizedName = name.lowercase()
            Genres.insertIgnore {
                it[Genres.id] = Uuid.random()
                it[Genres.name] = name
                it[Genres.normalizedName] = normalizedName
            }
            Genres.select(Genres.id).where { Genres.normalizedName eq normalizedName }.single()[Genres.id]
        }
        BookGenres.batchInsert(genreIds) { genreId ->
            this[BookGenres.bookId] = id
            this[BookGenres.genreId] = genreId
        }
    }

    internal fun loadBooks(rows: List<ResultRow>, now: Instant): List<Book> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it[Books.id] }
        val authors = loadBookAuthors(ids)
        val occupancy = loadBookOccupancy(ids, now)
        val ratings = loadBookRatings(ids)
        val genres = BookGenres.join(Genres, JoinType.INNER, BookGenres.genreId, Genres.id)
            .select(BookGenres.bookId, Genres.name)
            .where { BookGenres.bookId inList ids }
            .orderBy(Genres.normalizedName to SortOrder.ASC, Genres.id to SortOrder.ASC)
            .groupBy({ it[BookGenres.bookId] }, { it[Genres.name] })
        return rows.map { row ->
            val id = row[Books.id]
            Book(
                id = id.toJavaUuid(),
                fields = BookFields(
                    title = row[Books.title],
                    authors = authors.getValue(id),
                    genres = genres.getValue(id),
                    publisher = row[Books.publisher],
                    publicationYear = row[Books.publicationYear],
                    totalCopies = row[Books.totalCopies],
                    acceptingReservations = row[Books.acceptingReservations],
                    series = row[Books.series],
                    description = row[Books.description],
                    isbn = row[Books.isbn],
                ),
                createdAt = row[Books.createdAt].toInstant(),
                updatedAt = row[Books.updatedAt].toInstant(),
                archivedAt = row[Books.archivedAt]?.toInstant(),
                coverKey = row[Books.coverKey],
                occupancy = occupancy[id] ?: BookOccupancy(),
                rating = ratings[id] ?: BookRating(),
            )
        }
    }

    private fun containsText(column: Column<String>, value: String): Op<Boolean> =
        CustomFunction("strpos", IntegerColumnType(), column.lowerCase(), stringParam(value).lowerCase()) greater 0

    private inline fun writeBookRow(isbn: String?, block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            val duplicateIsbn = generateSequence<Throwable>(error) { it.cause }
                .filterIsInstance<PSQLException>()
                .any { it.sqlState == "23505" && it.serverErrorMessage?.constraint == "books_isbn_key" }
            if (isbn != null && duplicateIsbn) throw IsbnWriteConflict(isbn, error)
            throw error
        }
    }
}

internal fun loadBookAuthors(ids: List<Uuid>): Map<Uuid, List<String>> =
    BookAuthors.select(BookAuthors.bookId, BookAuthors.name)
        .where { BookAuthors.bookId inList ids }.orderBy(BookAuthors.position to SortOrder.ASC)
        .groupBy({ it[BookAuthors.bookId] }, { it[BookAuthors.name] })
