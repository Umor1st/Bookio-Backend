package ru.bookio.presentation.mapper

import ru.bookio.domain.model.AuthResult
import ru.bookio.domain.model.Registration
import ru.bookio.domain.model.User
import ru.bookio.presentation.dto.AuthResponse
import ru.bookio.presentation.dto.RegisterRequest
import ru.bookio.presentation.dto.UserDto

fun RegisterRequest.toDomain() = Registration(login, password, lastName, firstName, middleName, grade, classLetter)
fun User.toDto() = UserDto(id.toString(), login, lastName, firstName, middleName, grade, classLetter, role.name, status.name)
fun AuthResult.toDto() = AuthResponse(token, "Bearer", expiresAt.toString(), user.toDto())
