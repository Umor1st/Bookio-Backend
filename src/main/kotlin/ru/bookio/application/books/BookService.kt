package ru.bookio.application.books

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import ru.bookio.domain.error.*
import ru.bookio.domain.model.*
import ru.bookio.domain.repository.BookRepository
import ru.bookio.domain.repository.IsbnWriteConflict

class BookService(private val repository: BookRepository, private val clock: Clock) {
    private val dbDispatcher = Dispatchers.IO.limitedParallelism(5)

    suspend fun list(query: BookQuery, role: Role): CatalogPage<Book> = withContext(dbDispatcher) {
        if (query.archived && role != Role.LIBRARIAN) throw AuthError(AuthErrorCode.FORBIDDEN)
        validatePage(query.page)
        query.year?.let(::validYear)
        val search = query.search?.trim()?.takeUnless { it.isEmpty() }
        val author = query.author?.trim()
        val publisher = query.publisher?.trim()
        if (listOfNotNull(search, author, publisher).any { '\u0000' in it }) invalidBookData()
        repository.transaction(readOnly = true) {
            repository.listBooks(query.copy(search = search, author = author, publisher = publisher))
        }
    }

    suspend fun listGenres(page: CatalogPageRequest): CatalogPage<Genre> = withContext(dbDispatcher) {
        validatePage(page)
        repository.transaction(readOnly = true) { repository.listGenres(page) }
    }

    suspend fun get(id: UUID, role: Role): Book = withContext(dbDispatcher) {
        repository.transaction(readOnly = true) {
            val book = repository.find(id) ?: throw BookNotFound()
            if (book.archivedAt != null && role != Role.LIBRARIAN) throw BookNotFound()
            book
        }
    }

    suspend fun create(input: BookFields): Book {
        val fields = input.normalized()
        return writeWithIsbn {
            val now = clock.instant()
            val book = Book(UUID.randomUUID(), fields, now, now)
            repository.insert(book)
            storedBook(book.id)
        }
    }

    suspend fun update(id: UUID, patch: BookPatch): Book {
        val changes = patch.normalized()
        return writeWithIsbn {
            val book = lockedBook(id)
            if (book.archivedAt != null) throw BookNotFound()
            repository.update(
                book.copy(fields = changes.applyTo(book.fields), updatedAt = clock.instant()),
                replaceAuthors = changes.authors != null,
                replaceGenres = changes.genres != null,
            )
            storedBook(id)
        }
    }

    suspend fun archive(id: UUID) = withContext(dbDispatcher) {
        repository.transaction {
            val book = lockedBook(id)
            if (book.archivedAt == null) {
                val now = clock.instant()
                repository.update(book.copy(
                    fields = book.fields.copy(acceptingReservations = false),
                    updatedAt = now,
                    archivedAt = now,
                ))
            }
        }
    }

    suspend fun restore(id: UUID): Book = withContext(dbDispatcher) {
        repository.transaction {
            val book = lockedBook(id)
            if (book.archivedAt == null) return@transaction book
            repository.update(book.copy(archivedAt = null, updatedAt = clock.instant()))
            storedBook(id)
        }
    }

    private fun lockedBook(id: UUID) = repository.find(id, lock = true) ?: throw BookNotFound()

    private fun storedBook(id: UUID) = checkNotNull(repository.find(id))

    private suspend fun writeWithIsbn(block: () -> Book): Book = withContext(dbDispatcher) {
        var saved: Book? = null
        while (saved == null) {
            try {
                saved = repository.transaction(block = block)
            } catch (conflict: IsbnWriteConflict) {
                // The failed transaction has rolled back. Retry if the other writer already freed the ISBN.
                val owner = repository.transaction(readOnly = true) { repository.findIsbnOwner(conflict.isbn) }
                if (owner != null) throw IsbnAlreadyExists(owner.bookId, owner.archived)
                ensureActive()
            }
        }
        saved
    }

    private fun validatePage(page: CatalogPageRequest) {
        if (page.limit !in 1..100 || page.offset < 0) invalidBookData()
    }
}
