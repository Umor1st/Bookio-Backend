package ru.bookio.domain.error

enum class StudentErrorCode { STUDENT_NOT_FOUND, INVALID_ACCOUNT_STATE }

class StudentError(val code: StudentErrorCode) : RuntimeException(code.name)
