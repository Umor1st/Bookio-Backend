package ru.bookio.bootstrap

import ru.bookio.application.auth.AuthInputRules
import ru.bookio.domain.model.User
import ru.bookio.application.auth.CreateLibrarian
import ru.bookio.application.auth.CreateLibrarianResult
import ru.bookio.application.auth.UpdateLibrarian
import ru.bookio.application.auth.UpdateLibrarianResult
import ru.bookio.infrastructure.database.DatabaseConnection
import ru.bookio.infrastructure.database.PostgresAuthRepository
import ru.bookio.infrastructure.security.BCryptPasswordHasher
import java.time.Clock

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
    "update-librarian", env, "Некорректные данные профиля. $CREDENTIAL_RULES Фамилия, имя и отчество должны быть не длиннее 100 символов.",
) { console, config ->
    DatabaseConnection.open(config).use { connection ->
        val update = UpdateLibrarian(
            PostgresAuthRepository(connection.database), BCryptPasswordHasher(), Clock.systemUTC(),
        )
        val librarian = update.find()
            ?: return@withDatabaseConsole commandError("Сначала создайте библиотекаря командой create-librarian.", 3)
        println("Библиотекарь ${librarian.id}")
        val originalFields = librarian.librarianConsoleFields()
        originalFields.forEach { (label, value) -> println("$label: $value") }
        println("Нажмите Enter, чтобы сохранить текущее значение поля.")

        val lastName = console.readLine("Новая фамилия: ") ?: return@withDatabaseConsole inputEnded()
        val firstName = console.readLine("Новое имя: ") ?: return@withDatabaseConsole inputEnded()
        val middleName = console.readLine("Новое отчество (одиночный дефис удаляет отчество): ")
            ?: return@withDatabaseConsole inputEnded()
        val login = console.readLine("Новый логин: ")?.trim() ?: return@withDatabaseConsole inputEnded()
        val newLogin = login.ifEmpty { null }
        val newLastName = lastName.ifEmpty { null }
        val newFirstName = firstName.ifEmpty { null }
        val newMiddleName = if (middleName == "-") "" else middleName.ifEmpty { null }
        val updated = update.preview(librarian, newLogin, newLastName, newFirstName, newMiddleName)

        val password = console.readPassword("Новый пароль: ") ?: return@withDatabaseConsole inputEnded()
        try {
            val newPassword = password.takeIf { it.isNotEmpty() }?.concatToString()
            if (newPassword != null) {
                AuthInputRules.password(newPassword)
                val confirmation = console.readPassword("Повторите новый пароль: ") ?: return@withDatabaseConsole inputEnded()
                val matches = try {
                    password.contentEquals(confirmation)
                } finally {
                    confirmation.fill('\u0000')
                }
                if (!matches) return@withDatabaseConsole commandError("Пароли не совпадают.", 2)
            }
            if (updated != librarian || newPassword != null) {
                println("Изменения:")
                updated.librarianConsoleFields().forEach { (label, value) ->
                    val oldValue = originalFields.getValue(label)
                    if (oldValue != value) println("$label: $oldValue → $value")
                }
                if (newPassword != null) println("Пароль будет изменён, все текущие сеансы будут завершены.")
                val confirmation = console.readLine("Сохранить изменения? [да/нет]: ") ?: return@withDatabaseConsole inputEnded()
                if (!confirmation.trim().equals("да", ignoreCase = true)) {
                    println("Изменения отменены.")
                    return@withDatabaseConsole 0
                }
            }
            when (update.execute(newLogin, newPassword, newLastName, newFirstName, newMiddleName, librarian)) {
                UpdateLibrarianResult.UPDATED -> {
                    println("Учётная запись библиотекаря обновлена.")
                    0
                }
                UpdateLibrarianResult.NO_CHANGES -> {
                    println("Данные библиотекаря остались прежними.")
                    0
                }
                UpdateLibrarianResult.NOT_FOUND -> commandError("Сначала создайте библиотекаря командой create-librarian.", 3)
                UpdateLibrarianResult.LOGIN_IN_USE -> commandError("Этот логин уже занят.", 3)
                UpdateLibrarianResult.ACCOUNT_CHANGED ->
                    commandError("Данные библиотекаря изменились после открытия записи. Запустите команду заново.", 3)
            }
        } finally {
            password.fill('\u0000')
        }
    }
}

private fun User.librarianConsoleFields() = linkedMapOf(
    "Логин" to login,
    "Фамилия" to lastName,
    "Имя" to firstName,
    "Отчество" to (middleName ?: "—"),
).mapValues { (_, value) -> value.map { if (it.isISOControl()) '�' else it }.joinToString("") }
