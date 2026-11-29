package ru.bookio.domain.error

import java.util.UUID

class BookNotFound : RuntimeException()
class IsbnAlreadyExists(val bookId: UUID, val archived: Boolean) : RuntimeException()
