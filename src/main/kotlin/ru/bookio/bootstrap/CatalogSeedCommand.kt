package ru.bookio.bootstrap

import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ru.bookio.application.books.BookCoverService
import ru.bookio.application.books.MAX_COVER_BYTES
import ru.bookio.application.books.normalized
import ru.bookio.domain.model.BookFields
import ru.bookio.infrastructure.database.DatabaseConnection
import ru.bookio.infrastructure.database.PostgresBookRepository
import ru.bookio.infrastructure.storage.FileBookCoverStorage
import ru.bookio.infrastructure.storage.WebpBookCoverEncoder
import ru.bookio.presentation.mapper.toBookFields

internal data class AstCatalogEntry(val isbn: String, val book: BookFields, val coverFile: String)

internal fun loadAstCatalog(): List<AstCatalogEntry> {
    val json = checkNotNull(AstCatalogEntry::class.java.getResourceAsStream("/demo/catalog.json"))
        .bufferedReader(Charsets.UTF_8).use { it.readText() }
    val catalog = Json.parseToJsonElement(json).jsonArray.map { element ->
        val entry = element.jsonObject
        val coverFile = entry.getValue("coverFile").jsonPrimitive.content
        require(coverFile.matches(Regex("[0-9]{3}\\.png")))
        val book = JsonObject(entry - "coverFile").toBookFields().normalized()
        AstCatalogEntry(requireNotNull(book.isbn), book, coverFile)
    }
    require(catalog.isNotEmpty())
    require(catalog.map { it.isbn }.toSet().size == catalog.size)
    require(catalog.map { it.coverFile }.toSet().size == catalog.size)
    return catalog
}

internal fun runCatalogSeed(env: Map<String, String>, directory: String): Int = try {
    val config = AppConfig.fromEnvironment(env)
    val catalog = loadAstCatalog()
    val root = Path.of(directory)
    for (entry in catalog) {
        val file = root.resolve(entry.coverFile)
        require(Files.isRegularFile(file) && Files.size(file) in 1L..MAX_COVER_BYTES.toLong()) {
            "Файл обложки для ISBN ${entry.isbn} отсутствует или имеет недопустимый размер: ${entry.coverFile}"
        }
    }

    DatabaseConnection.open(config.database).use { db ->
        val repository = PostgresBookRepository(db.database)
        val clock = Clock.systemUTC()
        val covers = BookCoverService(
            repository, FileBookCoverStorage(config.coverStoragePath), WebpBookCoverEncoder(), clock,
        )
        runBlocking {
            installAstBooks(repository, catalog.map { it.book })
            var uploaded = 0
            for (entry in catalog) {
                val book = repository.transaction(readOnly = true) {
                    val owner = checkNotNull(repository.findIsbnOwner(entry.isbn))
                    repository.find(owner.bookId, clock.instant())
                }
                if (book == null || book.archivedAt != null || book.coverKey != null) continue
                try {
                    if (covers.addIfMissing(book.id, Files.readAllBytes(root.resolve(entry.coverFile)))) uploaded++
                } catch (failure: Exception) {
                    throw IllegalStateException("Не загружена обложка ${entry.coverFile} для ISBN ${entry.isbn}.", failure)
                }
            }
            println("Обложки: загружено $uploaded, пропущено ${catalog.size - uploaded}.")
        }
    }
    0
} catch (failure: Exception) {
    System.err.println("Ошибка seed-catalog: ${failure.message ?: failure.javaClass.simpleName}")
    1
}
