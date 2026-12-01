package ru.bookio.domain.error

import java.util.UUID

class BookNotFound : RuntimeException()
class IsbnAlreadyExists(val bookId: UUID, val archived: Boolean) : RuntimeException()

enum class BookConflictCode { STOCK_BELOW_COMMITTED, BOOK_HAS_ACTIVE_RESERVATIONS }

class BookConflict(val code: BookConflictCode) : RuntimeException()
