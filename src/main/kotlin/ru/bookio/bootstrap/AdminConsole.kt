package ru.bookio.bootstrap

import java.io.Console
import java.io.IOError
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.infrastructure.database.DatabaseConfig

internal const val CREDENTIAL_RULES = "Логин должен содержать 3–32 символа (A–Z, a–z, 0–9, ., _, -), " +
    "пароль — 8–64 печатных символа ASCII без пробелов."

internal fun withDatabaseConsole(
    name: String,
    env: Map<String, String>,
    invalidInputMessage: String,
    command: (Console, DatabaseConfig) -> Int,
): Int {
    val console = System.console() ?: return commandError("Команда $name требует интерактивного терминала.", 2)
    val config = try {
        AppConfig.databaseFromEnvironment(env) { variable, reason ->
            when (reason) {
                EnvironmentError.REQUIRED -> "Задайте переменную окружения $variable."
                EnvironmentError.INVALID_PORT -> "В переменной окружения $variable укажите порт от 1 до 65535."
            }
        }
    } catch (error: IllegalStateException) {
        return commandError(error.message ?: "Некорректная конфигурация базы данных.", 2)
    }
    return try {
        command(console, config)
    } catch (error: AuthError) {
        if (error.code == AuthErrorCode.INVALID_DATA) commandError(invalidInputMessage, 2)
        else commandError("Ошибка выполнения команды $name.", 1)
    } catch (_: IOError) {
        commandError("Не удалось прочитать данные из терминала.", 2)
    } catch (_: Exception) {
        commandError("Ошибка выполнения команды $name. Проверьте подключение к базе данных и миграции.", 1)
    }
}

internal fun inputEnded() = commandError("Ввод завершён до заполнения всех полей.", 2)

internal fun commandError(message: String, exitCode: Int): Int {
    System.err.println(message)
    return exitCode
}
