package ru.bookio.bootstrap

import java.io.Console
import java.io.IOError
import java.time.Clock
import ru.bookio.application.auth.CreateLibrarian
import ru.bookio.application.auth.CreateLibrarianResult
import ru.bookio.application.auth.UpdateLibrarian
import ru.bookio.application.auth.UpdateLibrarianResult
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.infrastructure.database.DatabaseConfig
import ru.bookio.infrastructure.database.DatabaseConnection
import ru.bookio.infrastructure.database.PostgresAuthRepository
import ru.bookio.infrastructure.security.BCryptPasswordHasher

private const val CREDENTIAL_RULES = "Логин должен содержать 3–32 символа (A–Z, a–z, 0–9, ., _, -), " +
    "пароль — 8–64 печатных символа ASCII без пробелов."

internal fun runCreateLibrarian(env: Map<String, String>): Int = withLibrarianConsole(
    "create-librarian", env,
    "Некорректные данные профиля. $CREDENTIAL_RULES Фамилия, имя и отчество должны быть не длиннее 100 символов.",
) { console, config ->
    val login = console.readLine("Логин: ") ?: return@withLibrarianConsole inputEnded()
    val lastName = console.readLine("Фамилия: ") ?: return@withLibrarianConsole inputEnded()
    val firstName = console.readLine("Имя: ") ?: return@withLibrarianConsole inputEnded()
    val middleName = console.readLine("Отчество (необязательно): ") ?: return@withLibrarianConsole inputEnded()
    val password = console.readPassword("Пароль: ") ?: return@withLibrarianConsole inputEnded()
    val result = try {
        DatabaseConnection.open(config).use { connection ->
            val create = CreateLibrarian(
                PostgresAuthRepository(connection.database),
                BCryptPasswordHasher(),
                Clock.systemUTC(),
            )
            create.execute(login, lastName, firstName, middleName, password.concatToString())
        }
    } finally {
        password.fill('\u0000')
    }
    when (result) {
        CreateLibrarianResult.CREATED -> {
            println("Учётная запись библиотекаря создана.")
            0
        }
        CreateLibrarianResult.ALREADY_CREATED -> {
            println("Библиотекарь с таким логином уже есть. Профиль и пароль сохранены.")
            0
        }
        CreateLibrarianResult.STUDENT_LOGIN_IN_USE -> commandError("Этот логин принадлежит ученику.", 3)
        CreateLibrarianResult.ANOTHER_LIBRARIAN_EXISTS -> commandError("Уже есть библиотекарь с другим логином.", 3)
    }
}

internal fun runUpdateLibrarian(env: Map<String, String>): Int = withLibrarianConsole(
    "update-librarian", env, "Некорректные данные для входа. $CREDENTIAL_RULES",
) { console, config ->
    val login = console.readLine("Новый логин (Enter — сохранить текущий): ") ?: return@withLibrarianConsole inputEnded()
    val password = console.readPassword("Новый пароль (Enter — сохранить текущий): ")
        ?: return@withLibrarianConsole inputEnded()
    val result = try {
        if (password.isNotEmpty()) {
            val confirmation = console.readPassword("Повторите новый пароль: ") ?: return@withLibrarianConsole inputEnded()
            val matches = try {
                password.contentEquals(confirmation)
            } finally {
                confirmation.fill('\u0000')
            }
            if (!matches) return@withLibrarianConsole commandError("Пароли не совпадают.", 2)
        }
        DatabaseConnection.open(config).use { connection ->
            val update = UpdateLibrarian(
                PostgresAuthRepository(connection.database),
                BCryptPasswordHasher(),
                Clock.systemUTC(),
            )
            update.execute(login.ifEmpty { null }, password.takeIf { it.isNotEmpty() }?.concatToString())
        }
    } finally {
        password.fill('\u0000')
    }

    when (result) {
        UpdateLibrarianResult.UPDATED -> {
            println("Данные для входа библиотекаря обновлены.")
            0
        }
        UpdateLibrarianResult.NO_CHANGES -> {
            println("Данные для входа остались прежними.")
            0
        }
        UpdateLibrarianResult.NOT_FOUND -> commandError("Сначала создайте библиотекаря командой create-librarian.", 3)
        UpdateLibrarianResult.LOGIN_IN_USE -> commandError("Этот логин уже занят.", 3)
    }
}

private fun withLibrarianConsole(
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

private fun inputEnded() = commandError("Ввод завершён до заполнения всех полей.", 2)

private fun commandError(message: String, exitCode: Int): Int {
    System.err.println(message)
    return exitCode
}
