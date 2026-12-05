package ru.bookio

import java.sql.DriverManager
import java.util.UUID
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolver
import org.testcontainers.postgresql.PostgreSQLContainer
import ru.bookio.infrastructure.database.DatabaseConfig

@ExtendWith(PostgresDatabaseExtension::class)
abstract class PostgresIntegrationTest {
    protected lateinit var databaseConfig: DatabaseConfig
        private set

    @BeforeEach
    fun prepareDatabase(config: DatabaseConfig) {
        databaseConfig = config
    }
}

internal class PostgresDatabaseExtension : ParameterResolver {
    override fun supportsParameter(parameterContext: ParameterContext, extensionContext: ExtensionContext): Boolean =
        parameterContext.parameter.type == DatabaseConfig::class.java

    override fun resolveParameter(parameterContext: ParameterContext, extensionContext: ExtensionContext): DatabaseConfig {
        val postgres = extensionContext.root
            .getStore(ExtensionContext.Namespace.create(PostgresDatabaseExtension::class.java))
            .computeIfAbsent(
                PostgreSQLContainer::class.java,
                { PostgreSQLContainer("postgres:17").apply { start() } },
                PostgreSQLContainer::class.java,
            )
        val databaseName = "bookio_test_${UUID.randomUUID().toString().replace("-", "")}"
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { admin ->
            admin.createStatement().use { it.executeUpdate("CREATE DATABASE $databaseName") }
        }
        return DatabaseConfig(postgres.host, postgres.firstMappedPort, databaseName, postgres.username, postgres.password)
    }
}
