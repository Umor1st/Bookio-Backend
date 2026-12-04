package ru.bookio.application.books

import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import ru.bookio.domain.error.*
import ru.bookio.domain.model.*
import ru.bookio.domain.repository.BookRepository
import ru.bookio.domain.repository.FavoriteRepository
import ru.bookio.domain.repository.IsbnWriteConflict
import ru.bookio.domain.repository.ReservationRepository
import ru.bookio.domain.repository.ReviewRepository

data class BookDetail(
    val book: Book,
    val isFavorite: Boolean = false,
    val canReview: Boolean = false,
    val myReview: Review? = null,
)

class BookService(
    private val repository: BookRepository,
    private val favorites: FavoriteRepository,
    private val clock: Clock,
    private val reservations: ReservationRepository,
    private val reviews: ReviewRepository,
) {
    private val dbDispatcher = Dispatchers.IO.limitedParallelism(5)
    private val bookWrite = BookWrite(repository, clock)

    suspend fun list(query: BookQuery, role: Role): CatalogPage<Book> = withContext(dbDispatcher) {
        if (query.archived && role != Role.LIBRARIAN) throw AuthError(AuthErrorCode.FORBIDDEN)
        requireValidPage(query.page)
        query.year?.let(::validYear)
        val search = query.search?.trim()?.takeUnless { it.isEmpty() }
        val author = query.author?.trim()
        val publisher = query.publisher?.trim()
        if (listOfNotNull(search, author, publisher).any { '\u0000' in it }) invalidBookData()
        repository.transaction(readOnly = true) {
            repository.listBooks(query.copy(search = search, author = author, publisher = publisher), clock.instant())
        }
    }

    suspend fun listGenres(page: CatalogPageRequest): CatalogPage<Genre> = withContext(dbDispatcher) {
        requireValidPage(page)
        repository.transaction(readOnly = true) { repository.listGenres(page) }
    }

    suspend fun get(id: UUID, viewer: User): BookDetail = withContext(dbDispatcher) {
        repository.transaction(readOnly = true) {
            val book = repository.find(id, clock.instant()) ?: throw BookNotFound()
            if (viewer.role == Role.LIBRARIAN) return@transaction BookDetail(book)
            if (book.archivedAt != null) throw BookNotFound()
            BookDetail(
                book,
                isFavorite = id in favorites.findBookIds(viewer.id, listOf(id)),
                canReview = reservations.hasIssued(viewer.id, id),
                myReview = reviews.find(viewer.id, id),
            )
        }
    }

    suspend fun create(input: BookFields): Book {
        val fields = input.normalized()
        return writeWithIsbnRetry {
            repository.transaction {
                val now = clock.instant()
                val book = Book(UUID.randomUUID(), fields, now, now)
                repository.insert(book)
                storedBook(book.id, now)
            }
        }
    }

    suspend fun update(id: UUID, patch: BookPatch): Book {
        val changes = patch.normalized()
        return writeWithIsbnRetry {
            bookWrite.run(id) { book, now ->
                if (book.archivedAt != null) throw BookNotFound()
                val fields = changes.applyTo(book.fields)
                if (fields.totalCopies < book.occupancy.committed) {
                    throw BookConflict(BookConflictCode.STOCK_BELOW_COMMITTED)
                }
                repository.update(
                    book.copy(fields = fields, updatedAt = now),
                    replaceAuthors = changes.authors != null,
                    replaceGenres = changes.genres != null,
                )
                storedBook(id, now)
            }
        }
    }

    suspend fun archive(id: UUID) = withContext(dbDispatcher) {
        bookWrite.run(id) { book, now ->
            if (book.archivedAt == null) {
                if (book.occupancy.committed > 0) throw BookConflict(BookConflictCode.BOOK_HAS_ACTIVE_RESERVATIONS)
                repository.update(book.copy(
                    fields = book.fields.copy(acceptingReservations = false),
                    updatedAt = now,
                    archivedAt = now,
                ))
            }
        }
    }

    suspend fun restore(id: UUID): Book = withContext(dbDispatcher) {
        bookWrite.run(id) { book, now ->
            if (book.archivedAt == null) return@run book
            repository.update(book.copy(archivedAt = null, updatedAt = now))
            storedBook(id, now)
        }
    }

    private fun storedBook(id: UUID, now: Instant) = checkNotNull(repository.find(id, now))

    private suspend fun writeWithIsbnRetry(block: () -> Book): Book = withContext(dbDispatcher) {
        var saved: Book? = null
        while (saved == null) {
            try {
                saved = block()
            } catch (conflict: IsbnWriteConflict) {
                // The failed transaction has rolled back. Retry if the other writer already freed the ISBN.
                val owner = repository.transaction(readOnly = true) { repository.findIsbnOwner(conflict.isbn) }
                if (owner != null) throw IsbnAlreadyExists(owner.bookId, owner.archived)
                ensureActive()
            }
        }
        saved
    }
}

internal fun requireValidPage(page: CatalogPageRequest) {
    if (page.limit !in 1..100 || page.offset < 0) invalidBookData()
}
