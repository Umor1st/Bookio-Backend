package ru.bookio.bootstrap

import java.time.Clock
import ru.bookio.application.auth.CreateLibrarian
import ru.bookio.application.auth.CreateLibrarianResult
import ru.bookio.application.auth.UpdateLibrarian
import ru.bookio.application.auth.UpdateLibrarianResult
import ru.bookio.infrastructure.database.DatabaseConnection
import ru.bookio.infrastructure.database.PostgresAuthRepository
import ru.bookio.infrastructure.security.BCryptPasswordHasher

internal fun runCreateLibrarian(env: Map<String, String>): Int = withDatabaseConsole(
    "create-librarian", env,
    "Некорректные данные профиля. $CREDENTIAL_RULES Фамилия, имя и отчество должны быть не длиннее 100 символов.",
) { console, config ->
    val login = console.readLine("Логин: ") ?: return@withDatabaseConsole inputEnded()
    val lastName = console.readLine("Фамилия: ") ?: return@withDatabaseConsole inputEnded()
    val firstName = console.readLine("Имя: ") ?: return@withDatabaseConsole inputEnded()
    val middleName = console.readLine("Отчество (необязательно): ") ?: return@withDatabaseConsole inputEnded()
    val password = console.readPassword("Пароль: ") ?: return@withDatabaseConsole inputEnded()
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

internal fun runUpdateLibrarian(env: Map<String, String>): Int = withDatabaseConsole(
    "update-librarian", env, "Некорректные данные для входа. $CREDENTIAL_RULES",
) { console, config ->
    val login = console.readLine("Новый логин (Enter — сохранить текущий): ") ?: return@withDatabaseConsole inputEnded()
    val password = console.readPassword("Новый пароль (Enter — сохранить текущий): ")
        ?: return@withDatabaseConsole inputEnded()
    val result = try {
        if (password.isNotEmpty()) {
            val confirmation = console.readPassword("Повторите новый пароль: ") ?: return@withDatabaseConsole inputEnded()
            val matches = try {
                password.contentEquals(confirmation)
            } finally {
                confirmation.fill('\u0000')
            }
            if (!matches) return@withDatabaseConsole commandError("Пароли не совпадают.", 2)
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
