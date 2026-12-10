package ru.bookio.bootstrap

import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import ru.bookio.application.books.BookService
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.IsbnAlreadyExists
import ru.bookio.domain.model.BookFields
import ru.bookio.infrastructure.database.DatabaseConnection
import ru.bookio.infrastructure.database.PostgresBookRepository
import ru.bookio.infrastructure.database.PostgresFavoriteRepository
import ru.bookio.infrastructure.database.PostgresReservationRepository
import ru.bookio.infrastructure.database.PostgresReviewRepository
import ru.bookio.infrastructure.security.BCryptPasswordHasher

internal fun runDemoSeed(env: Map<String, String>): Int {
    val password = env["BOOKIO_DEMO_PASSWORD"]
    if (env["BOOKIO_DEMO_TARGET"] != "demo" || password == null ||
        password.length < 12 || password.toByteArray(Charsets.UTF_8).size > 72
    ) {
        System.err.println("Для seed-demo задайте BOOKIO_DEMO_TARGET=demo и BOOKIO_DEMO_PASSWORD (от 12 символов, до 72 байт UTF-8).")
        return 2
    }

    return try {
        val catalog = loadAstCatalog().map { it.book }
        val config = AppConfig.databaseFromEnvironment(env)
        DatabaseConnection.open(config).use { database ->
            val installed = transaction(database.database) {
                maxAttempts = 1
                val jdbc = connection.connection as Connection
                jdbc.createStatement().use { statement ->
                    statement.execute("SELECT pg_advisory_xact_lock(183124927, 1)")
                    // Идентификатор книги остаётся прежним при редактировании и архивировании.
                    val alreadyInstalled = statement.executeQuery(
                        "SELECT EXISTS (SELECT FROM books WHERE id = '7cb10000-7c85-4b33-8c51-000000000101')",
                    ).use { it.next(); it.getBoolean(1) }
                    if (alreadyInstalled) return@transaction false

                    jdbc.prepareStatement("SELECT set_config('bookio.demo_password_hash', ?, true)").use {
                        it.setString(1, BCryptPasswordHasher().hash(password))
                        it.execute()
                    }
                    val sql = checkNotNull(object {}.javaClass.getResourceAsStream("/demo/seed.sql"))
                        .bufferedReader(Charsets.UTF_8).use { it.readText() }
                    statement.execute(sql)
                    true
                }
            }
            println(if (installed) "Демонстрационные данные добавлены." else "Демонстрационный набор уже установлен.")
            runBlocking { installAstBooks(PostgresBookRepository(database.database), catalog) }
        }
        0
    } catch (exception: SQLException) {
        System.err.println("Ошибка seed-demo. Команду можно повторить. SQLSTATE: ${exception.sqlState}")
        1
    } catch (exception: AuthError) {
        System.err.println("Ошибка seed-demo: данные каталога не прошли проверку (${exception.code}).")
        1
    } catch (exception: IllegalArgumentException) {
        System.err.println("Ошибка seed-demo: неверный формат демонстрационного каталога.")
        1
    } catch (exception: IllegalStateException) {
        System.err.println("Ошибка seed-demo: проверьте параметры подключения и доступность PostgreSQL.")
        1
    }
}

internal suspend fun installAstBooks(repository: PostgresBookRepository, catalog: List<BookFields>) {
    val favorites = PostgresFavoriteRepository(repository)
    val reviews = PostgresReviewRepository()
    val books = BookService(repository, favorites, Clock.systemUTC(), PostgresReservationRepository(favorites, reviews), reviews)
    val missing = repository.transaction(readOnly = true) {
        catalog.filter { repository.findIsbnOwner(requireNotNull(it.isbn)) == null }
    }

    var created = 0
    for (book in missing) {
        try {
            books.create(book)
            created++
        } catch (_: IsbnAlreadyExists) {
            // Другая запись могла занять этот ISBN после проверки.
        }
    }
    println("Книжный каталог: добавлено $created, пропущено по ISBN ${catalog.size - created}.")
}
