package ru.bookio

import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import ru.bookio.bootstrap.runDemoSeed

class DemoSeedPostgresTest : PostgresIntegrationTest() {
    @Test
    fun createsCatalogWithoutCoversAndPreservesExistingIsbnAndItsCoverOnRepeat() {
        val config = databaseConfig
        val env = mapOf(
            "DB_HOST" to config.host,
            "DB_PORT" to config.port.toString(),
            "DB_NAME" to config.name,
            "DB_USER" to config.user,
            "DB_PASSWORD" to config.password,
            "BOOKIO_DEMO_TARGET" to "demo",
            "BOOKIO_DEMO_PASSWORD" to "demo-test-password",
        )
        val isbn = "9785171464844"
        val coverKey = "fc1efedd-dfd4-462f-8b64-2e5ad4e4cc46.webp"
        assertEquals(0, runDemoSeed(env))
        DriverManager.getConnection("jdbc:postgresql://${config.host}:${config.port}/${config.name}", config.user, config.password)
            .use { connection ->
                connection.createStatement().use { sql ->
                    sql.executeQuery(
                        """
                        SELECT count(*), count(cover_path), count(DISTINCT isbn), min(total_copies), max(total_copies)
                        FROM books WHERE isbn IS NOT NULL
                        """.trimIndent(),
                    ).use { rows ->
                        rows.next()
                        assertEquals(listOf(100, 0, 100, 25, 32), (1..5).map(rows::getInt))
                    }
                    sql.executeQuery(
                        """
                        SELECT name FROM genres JOIN book_genres ON genre_id = genres.id
                        JOIN books ON book_id = books.id WHERE isbn = '$isbn' ORDER BY name
                        """.trimIndent(),
                    ).use { rows ->
                        val genres = buildSet { while (rows.next()) add(rows.getString(1)) }
                        assertEquals(setOf("Психологическая проза", "Философская проза"), genres)
                    }
                    assertEquals(1, sql.executeUpdate(
                        """
                        UPDATE books SET title = 'Edited catalog entry', cover_path = '$coverKey', total_copies = 19,
                          accepting_reservations = false, archived_at = now() WHERE isbn = '$isbn'
                        """.trimIndent(),
                    ))
                    assertEquals(0, runDemoSeed(env))
                    sql.executeQuery(
                        """
                        SELECT count(*) FROM books WHERE isbn = '$isbn'
                          AND title = 'Edited catalog entry' AND cover_path = '$coverKey'
                          AND total_copies = 19 AND archived_at IS NOT NULL
                        """.trimIndent(),
                    ).use { rows ->
                        rows.next()
                        assertEquals(1, rows.getInt(1))
                    }
                    sql.executeQuery(
                        "SELECT (SELECT count(*) FROM books), (SELECT count(*) FROM reservations), (SELECT count(*) FROM users)",
                    ).use { rows ->
                        rows.next()
                        assertEquals(listOf(106, 9, 5), (1..3).map(rows::getInt))
                    }
                }
            }
    }
}
