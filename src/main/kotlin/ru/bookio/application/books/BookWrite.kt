package ru.bookio.application.books

import ru.bookio.domain.error.BookConflict
import ru.bookio.domain.error.BookNotFound
import ru.bookio.domain.error.ReservationError
import ru.bookio.domain.model.Book
import ru.bookio.domain.repository.BookRepository
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.*

internal class BookWrite(private val books: BookRepository, private val clock: Clock) {
    fun <T> run(id: UUID, block: (Book, Instant) -> T): T = run({ id }, block)

    fun <T> run(resolveBookId: () -> UUID, block: (Book, Instant) -> T): T = books.transaction {
        val id = resolveBookId()
        if (!books.lock(id)) throw BookNotFound()
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        books.expirePickupReservations(id, now)
        val book = checkNotNull(books.find(id, now))
        try {
            Result.success(block(book, now))
        } catch (error: BookConflict) {
            Result.failure(error)
        } catch (error: ReservationError) {
            Result.failure(error)
        }
    }.getOrThrow()
}
