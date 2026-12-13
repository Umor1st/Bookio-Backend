package ru.bookio.bootstrap

import ru.bookio.infrastructure.database.DatabaseConfig
import java.net.URI
import java.nio.file.Path

internal enum class EnvironmentError { REQUIRED, INVALID_PORT }

data class AppConfig(
    val port: Int,
    val database: DatabaseConfig,
    val publicOrigin: String,
    val coverStoragePath: Path,
    val authTrustedProxyAddress: String? = null,
) {
    companion object {
        fun fromEnvironment(env: Map<String, String>) = AppConfig(
            port = env.port("PORT"),
            database = databaseFromEnvironment(env),
            publicOrigin = publicOrigin(env.required("PUBLIC_ORIGIN")),
            coverStoragePath = Path.of(env.required("COVER_STORAGE_PATH")),
            authTrustedProxyAddress = env["AUTH_TRUSTED_PROXY_ADDRESS"]?.takeIf { it.isNotBlank() },
        )

        fun databaseFromEnvironment(env: Map<String, String>) =
            databaseFromEnvironment(env, ::environmentErrorMessage)

        internal fun databaseFromEnvironment(
            env: Map<String, String>,
            errorMessage: (String, EnvironmentError) -> String,
        ) = DatabaseConfig(
            host = env.required("DB_HOST", errorMessage),
            port = env.port("DB_PORT", errorMessage),
            name = env.required("DB_NAME", errorMessage),
            user = env.required("DB_USER", errorMessage),
            password = env.required("DB_PASSWORD", errorMessage),
        )

        private fun Map<String, String>.required(
            name: String,
            errorMessage: (String, EnvironmentError) -> String = ::environmentErrorMessage,
        ): String = this[name]?.takeIf { it.isNotBlank() }
            ?: error(errorMessage(name, EnvironmentError.REQUIRED))

        private fun Map<String, String>.port(
            name: String,
            errorMessage: (String, EnvironmentError) -> String = ::environmentErrorMessage,
        ): Int = required(name, errorMessage).toIntOrNull()?.takeIf { it in 1..65_535 }
            ?: error(errorMessage(name, EnvironmentError.INVALID_PORT))

        private fun environmentErrorMessage(name: String, reason: EnvironmentError): String = when (reason) {
            EnvironmentError.REQUIRED -> "Environment variable $name is required"
            EnvironmentError.INVALID_PORT -> "Environment variable $name must be a valid port"
        }

        private fun publicOrigin(value: String): String {
            val origin = runCatching { URI(value) }.getOrNull()
            require(origin != null && origin.scheme in setOf("http", "https") && origin.host != null &&
                origin.rawUserInfo == null && origin.rawQuery == null && origin.rawFragment == null &&
                origin.rawPath in setOf("", "/") && (origin.port == -1 || origin.port in 1..65_535)
            ) { "PUBLIC_ORIGIN must be an HTTP(S) origin" }
            return value.removeSuffix("/")
        }
    }
}
