package ru.bookio.infrastructure.database

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.postgresql.util.PSQLException
import ru.bookio.domain.error.AuthError
import ru.bookio.domain.error.AuthErrorCode
import ru.bookio.domain.model.*
import ru.bookio.domain.repository.AccountDeletionRepository
import ru.bookio.domain.repository.LibrarianRepository
import ru.bookio.domain.repository.StudentRepository
import java.sql.Connection
import java.time.Instant
import java.util.*
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

internal object Users : Table("users") {
    val id = uuid("id"); val login = varchar("login", 32).nullable(); val passwordHash = varchar("password_hash", 60).nullable()
    val lastName = varchar("last_name", 100).nullable(); val firstName = varchar("first_name", 100).nullable(); val middleName = varchar("middle_name", 100).nullable()
    val grade = short("grade").nullable(); val classLetter = varchar("class_letter", 5).nullable()
    val role = varchar("role", 16); val status = varchar("status", 16)
    val createdAt = timestamp("created_at"); val updatedAt = timestamp("updated_at")
    val deletedAt = timestamp("deleted_at").nullable()
}
private object Sessions : Table("sessions") {
    val id = uuid("id"); val userId = uuid("user_id"); val hash = varchar("token_hash", 64)
    val createdAt = timestamp("created_at"); val expiresAt = timestamp("expires_at"); val revokedAt = timestamp("revoked_at").nullable()
}
class PostgresAuthRepository(private val database: Database) : AccountDeletionRepository, LibrarianRepository, StudentRepository {
    override fun <T> transaction(block: () -> T): T = try {
        transaction(database) { block() }
    } catch (e: Exception) {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is PSQLException && cause.sqlState == "23505" && cause.serverErrorMessage?.constraint == "users_login_key") throw AuthError(AuthErrorCode.LOGIN_ALREADY_EXISTS)
            cause = cause.cause
        }
        throw e
    }
    private fun row(row: ResultRow) = User(
        row[Users.id].toJavaUuid(), checkNotNull(row[Users.login]), checkNotNull(row[Users.passwordHash]),
        checkNotNull(row[Users.lastName]), checkNotNull(row[Users.firstName]), row[Users.middleName],
        row[Users.grade]?.toInt(), row[Users.classLetter], Role.valueOf(row[Users.role]), AccountStatus.valueOf(row[Users.status]),
    )
    override fun findUser(login: String, lock: Boolean): User? {
        val query = Users.selectAll().where { (Users.login eq login) and Users.deletedAt.isNull() }
        if (lock) query.forUpdate()
        return query.singleOrNull()?.let(::row)
    }

    private fun studentRow(row: ResultRow, hasOverdue: Expression<Boolean>) = Student(
        id = row[Users.id].toJavaUuid(),
        login = checkNotNull(row[Users.login]),
        lastName = checkNotNull(row[Users.lastName]),
        firstName = checkNotNull(row[Users.firstName]),
        middleName = row[Users.middleName],
        grade = checkNotNull(row[Users.grade]).toInt(),
        classLetter = checkNotNull(row[Users.classLetter]),
        status = AccountStatus.valueOf(row[Users.status]),
        hasOverdue = row[hasOverdue],
    )

    private fun studentOverdue(now: Instant) = exists(Reservations.select(Reservations.id).where {
        (Reservations.studentId eq Users.id) and overdueLoan(now)
    })

    private fun students(hasOverdue: Expression<Boolean>) = Users.select(
        Users.id, Users.login, Users.lastName, Users.firstName, Users.middleName,
        Users.grade, Users.classLetter, Users.status, hasOverdue,
    ).where { (Users.role eq Role.STUDENT.name) and Users.deletedAt.isNull() }

    override fun listStudents(query: StudentQuery, now: Instant): StudentPage =
        transaction(db = database, transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) {
            val hasOverdue = studentOverdue(now)
            val matches = students(hasOverdue)
            query.status?.let { status -> matches.andWhere { Users.status eq status.name } }
            query.grade?.let { grade -> matches.andWhere { Users.grade eq grade.toShort() } }
            query.classLetter?.let { letter ->
                matches.andWhere { Users.classLetter.lowerCase() eq stringParam(letter).lowerCase() }
            }
            if (query.overdueOnly) matches.andWhere { hasOverdue }
            val total = matches.count()
            val (limit, offset) = query.page
            val items = matches.orderBy(
                Users.grade to SortOrder.ASC,
                Users.classLetter.lowerCase() to SortOrder.ASC,
                Users.lastName.lowerCase() to SortOrder.ASC,
                Users.firstName.lowerCase() to SortOrder.ASC,
                Users.id to SortOrder.ASC,
            ).limit(limit).offset(offset.toLong()).map { studentRow(it, hasOverdue) }
            StudentPage(items, total, limit, offset)
        }

    override fun findStudent(id: UUID, now: Instant, lock: Boolean): Student? {
        val hasOverdue = studentOverdue(now)
        val query = students(hasOverdue).andWhere { Users.id eq id.toKotlinUuid() }
        if (lock) query.forUpdate()
        return query.singleOrNull()?.let { studentRow(it, hasOverdue) }
    }

    override fun updateStudentProfile(student: Student, now: Instant) {
        val updated = Users.update({ (Users.id eq student.id.toKotlinUuid()) and (Users.role eq Role.STUDENT.name) }) {
            it[lastName] = student.lastName
            it[firstName] = student.firstName
            it[middleName] = student.middleName
            it[grade] = student.grade.toShort()
            it[classLetter] = student.classLetter
            it[updatedAt] = now
        }
        check(updated == 1)
    }

    override fun updateStudentStatus(id: UUID, status: AccountStatus, now: Instant) {
        val updated = Users.update({ (Users.id eq id.toKotlinUuid()) and (Users.role eq Role.STUDENT.name) }) {
            it[Users.status] = status.name
            it[updatedAt] = now
        }
        check(updated == 1)
    }

    override fun librarianExists(): Boolean = !Users.select(Users.id)
        .where { Users.role eq Role.LIBRARIAN.name }
        .limit(1)
        .empty()

    override fun insertLibrarianIfAvailable(user: User, now: Instant): Boolean = Users.insertIgnore {
        setNewUserFields(it, user, now)
    }.insertedCount == 1

    override fun findLibrarianForUpdate(): User? = Users.selectAll()
        .where { Users.role eq Role.LIBRARIAN.name }
        .forUpdate()
        .singleOrNull()?.let(::row)

    override fun updateLibrarian(user: User, now: Instant) {
        val updated = Users.update({ (Users.id eq user.id.toKotlinUuid()) and (Users.role eq Role.LIBRARIAN.name) }) {
            it[Users.login] = user.login
            it[Users.passwordHash] = user.passwordHash
            it[Users.lastName] = user.lastName
            it[Users.firstName] = user.firstName
            it[Users.middleName] = user.middleName
            it[updatedAt] = now
        }
        check(updated == 1)
    }

    private fun setNewUserFields(statement: UpdateBuilder<*>, user: User, now: Instant) {
        statement[Users.id] = user.id.toKotlinUuid()
        statement[Users.login] = user.login
        statement[Users.createdAt] = now
        setUserFields(statement, user, now)
    }

    private fun setUserFields(statement: UpdateBuilder<*>, user: User, now: Instant) {
        statement[Users.passwordHash] = user.passwordHash
        statement[Users.lastName] = user.lastName
        statement[Users.firstName] = user.firstName
        statement[Users.middleName] = user.middleName
        statement[Users.grade] = user.grade?.toShort()
        statement[Users.classLetter] = user.classLetter
        statement[Users.role] = user.role.name
        statement[Users.status] = user.status.name
        statement[Users.updatedAt] = now
    }
    override fun saveUser(user: User, now: Instant, existing: Boolean) {
        if (existing) {
            val updated = Users.update({ (Users.id eq user.id.toKotlinUuid()) and Users.deletedAt.isNull() }) {
                it[login] = user.login
                setUserFields(it, user, now)
            }
            check(updated == 1)
        } else Users.insert {
            setNewUserFields(it, user, now)
        }
    }
    override fun revokeUserSessions(userId: UUID, now: Instant) { Sessions.update({ (Sessions.userId eq userId.toKotlinUuid()) and Sessions.revokedAt.isNull() }) { it[revokedAt] = now } }
    override fun createSession(session: Session) { Sessions.insert { it[id] = session.id.toKotlinUuid(); it[userId] = session.userId.toKotlinUuid(); it[hash] = session.tokenHash; it[createdAt] = session.createdAt; it[expiresAt] = session.expiresAt; it[revokedAt] = null } }
    override fun findSessionUser(hash: String, now: Instant): User? =
        Sessions.join(Users, JoinType.INNER, Sessions.userId, Users.id).selectAll().where {
            (Sessions.hash eq hash) and Sessions.revokedAt.isNull() and (Sessions.expiresAt greater now) and Users.deletedAt.isNull()
        }.singleOrNull()?.let(::row)

    override fun lockSession(hash: String) {
        Sessions.select(Sessions.id).where { Sessions.hash eq hash }.forUpdate().singleOrNull()
    }

    override fun findReviewedBookIds(studentId: UUID): List<UUID> =
        Reviews.select(Reviews.bookId).where { Reviews.studentId eq studentId.toKotlinUuid() }
            .map { it[Reviews.bookId].toJavaUuid() }

    override fun eraseStudentAccount(studentId: UUID, now: Instant) {
        val id = studentId.toKotlinUuid()
        Sessions.deleteWhere { Sessions.userId eq id }
        Favorites.deleteWhere { Favorites.studentId eq id }
        Reviews.deleteWhere { Reviews.studentId eq id }
        val updated = Users.update({ (Users.id eq id) and (Users.role eq Role.STUDENT.name) and Users.deletedAt.isNull() }) {
            it[login] = null
            it[passwordHash] = null
            it[lastName] = null
            it[firstName] = null
            it[middleName] = null
            it[grade] = null
            it[classLetter] = null
            it[deletedAt] = now
            it[updatedAt] = now
        }
        check(updated == 1)
    }
    override fun revokeSession(hash: String, now: Instant): Boolean = Sessions.update({ (Sessions.hash eq hash) and Sessions.revokedAt.isNull() and (Sessions.expiresAt greater now) }) { it[revokedAt] = now } == 1
}
