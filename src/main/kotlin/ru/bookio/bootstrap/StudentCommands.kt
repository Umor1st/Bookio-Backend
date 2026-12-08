package ru.bookio.bootstrap

import java.io.Console
import java.time.Clock
import ru.bookio.application.auth.AuthInputRules
import ru.bookio.application.students.MiddleNameChange
import ru.bookio.application.students.StudentPatch
import ru.bookio.application.students.UpdateStudentAccount
import ru.bookio.application.students.UpdateStudentAccountResult
import ru.bookio.domain.model.AccountStatus
import ru.bookio.domain.model.User
import ru.bookio.infrastructure.database.DatabaseConnection
import ru.bookio.infrastructure.database.PostgresAuthRepository
import ru.bookio.infrastructure.database.PostgresBookRepository
import ru.bookio.infrastructure.database.PostgresFavoriteRepository
import ru.bookio.infrastructure.database.PostgresReservationRepository
import ru.bookio.infrastructure.database.PostgresReviewRepository
import ru.bookio.infrastructure.security.BCryptPasswordHasher

internal fun runUpdateStudent(env: Map<String, String>): Int = withDatabaseConsole(
    "update-student", env,
    "Некорректные данные ученика. $CREDENTIAL_RULES ФИО — до 100 символов на поле, " +
        "номер класса — от 1 до 11, буква класса — до 5 символов.",
) { console, config ->
    val login = console.readLine("Текущий логин ученика: ") ?: return@withDatabaseConsole inputEnded()
    DatabaseConnection.open(config).use { connection ->
        val database = connection.database
        val books = PostgresBookRepository(database)
        val reservations = PostgresReservationRepository(PostgresFavoriteRepository(books), PostgresReviewRepository())
        val update = UpdateStudentAccount(
            PostgresAuthRepository(database), books, reservations, BCryptPasswordHasher(), Clock.systemUTC(),
        )
        val student = update.find(login.trim()) ?: return@withDatabaseConsole commandError("Ученик не найден.", 3)
        editStudent(console, update, student)
    }
}

private fun editStudent(console: Console, update: UpdateStudentAccount, student: User): Int {
    println("Ученик ${student.id}")
    val originalFields = student.consoleFields()
    originalFields.forEach { (label, value) -> println("$label: $value") }
    println("Нажмите Enter, чтобы сохранить текущее значение поля.")

    val lastName = console.readLine("Новая фамилия: ") ?: return inputEnded()
    val firstName = console.readLine("Новое имя: ") ?: return inputEnded()
    val middleName = console.readLine("Новое отчество (одиночный дефис удаляет отчество): ") ?: return inputEnded()
    val grade = console.readLine("Новый номер класса: ")?.trim() ?: return inputEnded()
    val classLetter = console.readLine("Новая буква класса: ") ?: return inputEnded()
    val login = console.readLine("Новый логин: ")?.trim() ?: return inputEnded()
    val status = console.readLine("Новый статус (PENDING / ACTIVE / REJECTED): ")?.trim() ?: return inputEnded()
    val profile = StudentPatch(
        lastName.ifEmpty { null },
        firstName.ifEmpty { null },
        middleName.ifEmpty { null }?.let { MiddleNameChange(it.takeUnless { value -> value == "-" }) },
        grade.ifEmpty { null }?.let { it.toIntOrNull() ?: return commandError("Введите номер класса от 1 до 11.", 2) },
        classLetter.ifEmpty { null },
    )
    val newStatus = status.ifEmpty { null }?.let { value ->
        AccountStatus.entries.find { it.name.equals(value, ignoreCase = true) }
            ?: return commandError("Введите PENDING, ACTIVE или REJECTED.", 2)
    }
    val updated = update.preview(student, profile, login.ifEmpty { null }, newStatus)

    val password = console.readPassword("Новый пароль: ") ?: return inputEnded()
    try {
        val newPassword = password.takeIf { it.isNotEmpty() }?.concatToString()
        if (newPassword != null) {
            AuthInputRules.password(newPassword)
            val confirmation = console.readPassword("Повторите новый пароль: ") ?: return inputEnded()
            val matches = try {
                password.contentEquals(confirmation)
            } finally {
                confirmation.fill('\u0000')
            }
            if (!matches) return commandError("Пароли не совпадают.", 2)
        }

        if (updated != student || newPassword != null) {
            println("Изменения:")
            updated.consoleFields().forEach { (label, value) ->
                val oldValue = originalFields.getValue(label)
                if (oldValue != value) println("$label: $oldValue → $value")
            }
            if (newPassword != null) println("Пароль будет изменён, все текущие сеансы будут завершены.")
            val confirmation = console.readLine("Сохранить изменения? [да/нет]: ") ?: return inputEnded()
            if (!confirmation.trim().equals("да", ignoreCase = true)) {
                println("Изменения отменены.")
                return 0
            }
        }

        return when (update.execute(student, updated, newPassword)) {
            UpdateStudentAccountResult.UPDATED -> {
                println("Учётная запись ученика обновлена.")
                0
            }
            UpdateStudentAccountResult.NO_CHANGES -> {
                println("Данные ученика остались прежними.")
                0
            }
            UpdateStudentAccountResult.ACCOUNT_CHANGED ->
                commandError("Данные ученика изменились после открытия записи. Запустите команду заново.", 3)
            UpdateStudentAccountResult.LOGIN_IN_USE -> commandError("Этот логин уже занят.", 3)
            UpdateStudentAccountResult.ACTIVE_RESERVATIONS ->
                commandError("У ученика есть незакрытые заявки или выдачи. Смена статуса отменена.", 3)
        }
    } finally {
        password.fill('\u0000')
    }
}

private fun User.consoleFields() = linkedMapOf(
    "Логин" to login,
    "Фамилия" to lastName,
    "Имя" to firstName,
    "Отчество" to (middleName ?: "—"),
    "Номер класса" to grade.toString(),
    "Буква класса" to classLetter.orEmpty(),
    "Статус" to status.name,
).mapValues { (_, value) -> value.map { if (it.isISOControl()) '�' else it }.joinToString("") }
