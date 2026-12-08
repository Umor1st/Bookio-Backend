package ru.bookio.infrastructure.database

import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.jdbc.*
import org.postgresql.util.PSQLException
import ru.bookio.domain.model.*
import ru.bookio.domain.model.ReservationStatus.*
import ru.bookio.domain.repository.ActiveReservationWriteConflict
import ru.bookio.domain.repository.FavoriteRepository
import ru.bookio.domain.repository.ReservationRepository
import ru.bookio.domain.repository.ReviewRepository

private val reservedStatuses = listOf(PROCESSING, APPROVED)
private val activeStatuses = ReservationStatus.entries.filter { it.active }

internal object Reservations : Table("reservations") {
    val id = uuid("id")
    val studentId = uuid("student_id")
    val bookId = uuid("book_id")
    val status = enumerationByName<ReservationStatus>("status", 16)
    val requestedDurationDays = integer("requested_duration_days")
    val approvedDurationDays = integer("approved_duration_days").nullable()
    val createdAt = timestampWithTimeZone("created_at")
    val approvedAt = timestampWithTimeZone("approved_at").nullable()
    val pickupDeadlineAt = timestampWithTimeZone("pickup_deadline_at").nullable()
    val issuedAt = timestampWithTimeZone("issued_at").nullable()
    val dueAt = timestampWithTimeZone("due_at").nullable()
    val closedAt = timestampWithTimeZone("closed_at").nullable()
    val closeReason = enumerationByName<CloseReason>("close_reason", 24).nullable()
    val rejectionReason = varchar("rejection_reason", 500).nullable()
}

internal fun expiredPickup(now: Instant): Op<Boolean> =
    (Reservations.status eq APPROVED) and
        (Reservations.pickupDeadlineAt lessEq now.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC))

private fun expiredLoan(now: Instant): Op<Boolean> =
    (Reservations.status eq ISSUED) and
        (Reservations.dueAt lessEq now.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC))

internal fun overdueLoan(now: Instant): Op<Boolean> = (Reservations.status eq OVERDUE) or expiredLoan(now)

private fun effectiveStatus(now: Instant): ExpressionWithColumnType<ReservationStatus> = Case()
    .When(expiredPickup(now), QueryParameter(COMPLETED, Reservations.status.columnType))
    .When(expiredLoan(now), QueryParameter(OVERDUE, Reservations.status.columnType))
    .Else(Reservations.status)

internal fun loadBookOccupancy(ids: List<Uuid>, now: Instant): Map<Uuid, BookOccupancy> {
    val count = Reservations.id.count()
    return Reservations.select(Reservations.bookId, Reservations.status, count).where {
        (Reservations.bookId inList ids) and (Reservations.status inList activeStatuses) and
            not(expiredPickup(now))
    }.groupBy(Reservations.bookId, Reservations.status)
        .groupBy { it[Reservations.bookId] }
        .mapValues { (_, rows) ->
            val (reserved, borrowed) = rows.partition { it[Reservations.status] in reservedStatuses }
            BookOccupancy(reserved.sumOf { it[count] }.toInt(), borrowed.sumOf { it[count] }.toInt())
        }
}

class PostgresReservationRepository(
    private val favorites: FavoriteRepository,
    private val reviews: ReviewRepository,
) : ReservationRepository {
    override fun findBooksWithActiveReservations(studentId: UUID): List<UUID> =
        Reservations.select(Reservations.bookId).withDistinct().where {
            (Reservations.studentId eq studentId.toKotlinUuid()) and (Reservations.status inList activeStatuses)
        }.map { it[Reservations.bookId].toJavaUuid() }

    override fun hasEffectiveActiveReservations(studentId: UUID, now: Instant): Boolean =
        !Reservations.select(Reservations.id).where {
            (Reservations.studentId eq studentId.toKotlinUuid()) and (effectiveStatus(now) inList activeStatuses)
        }.empty()

    override fun clearRejectionReasons(studentId: UUID) {
        Reservations.update({ (Reservations.studentId eq studentId.toKotlinUuid()) and Reservations.rejectionReason.isNotNull() }) {
            it[rejectionReason] = null
        }
    }

    override fun findBooksWithDueTransitions(now: Instant): List<UUID> =
        Reservations.select(Reservations.bookId).withDistinct()
            .where { expiredPickup(now) or expiredLoan(now) }
            .map { it[Reservations.bookId].toJavaUuid() }

    override fun markOverdueLoans(bookId: UUID, now: Instant) {
        Reservations.update({ (Reservations.bookId eq bookId.toKotlinUuid()) and expiredLoan(now) }) {
            it[status] = OVERDUE
        }
    }

    override fun hasOverdue(studentId: UUID, now: Instant): Boolean =
        !Reservations.select(Reservations.id).where {
            (Reservations.studentId eq studentId.toKotlinUuid()) and overdueLoan(now)
        }.empty()

    override fun hasActive(studentId: UUID, bookId: UUID): Boolean =
        !Reservations.select(Reservations.id).where {
            (Reservations.studentId eq studentId.toKotlinUuid()) and (Reservations.bookId eq bookId.toKotlinUuid()) and
                (Reservations.status inList activeStatuses)
        }.empty()

    override fun hasIssued(studentId: UUID, bookId: UUID): Boolean =
        !Reservations.select(Reservations.id).where {
            (Reservations.studentId eq studentId.toKotlinUuid()) and
                (Reservations.bookId eq bookId.toKotlinUuid()) and Reservations.issuedAt.isNotNull()
        }.empty()

    override fun insert(reservation: Reservation) {
        try {
            Reservations.insert {
                it[id] = reservation.id.toKotlinUuid()
                it[studentId] = reservation.studentId.toKotlinUuid()
                it[bookId] = reservation.bookId.toKotlinUuid()
                it[status] = reservation.status
                it[requestedDurationDays] = reservation.requestedDurationDays
                it[createdAt] = reservation.createdAt.atOffset(ZoneOffset.UTC)
            }
        } catch (error: Exception) {
            val duplicate = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<PSQLException>().any {
                it.sqlState == "23505" && it.serverErrorMessage?.constraint == "reservations_one_active_per_student_book_idx"
            }
            if (duplicate) throw ActiveReservationWriteConflict(error)
            throw error
        }
    }

    override fun findBookId(id: UUID, studentId: UUID?): UUID? {
        val query = Reservations.select(Reservations.bookId).where { Reservations.id eq id.toKotlinUuid() }
        if (studentId != null) query.andWhere { Reservations.studentId eq studentId.toKotlinUuid() }
        return query.singleOrNull()?.get(Reservations.bookId)?.toJavaUuid()
    }

    override fun updateTransition(reservation: Reservation) {
        val updated = Reservations.update({ Reservations.id eq reservation.id.toKotlinUuid() }) {
            it[status] = reservation.status
            it[approvedDurationDays] = reservation.approvedDurationDays
            it[approvedAt] = reservation.approvedAt?.atOffset(ZoneOffset.UTC)
            it[pickupDeadlineAt] = reservation.pickupDeadlineAt?.atOffset(ZoneOffset.UTC)
            it[issuedAt] = reservation.issuedAt?.atOffset(ZoneOffset.UTC)
            it[dueAt] = reservation.dueAt?.atOffset(ZoneOffset.UTC)
            it[closedAt] = reservation.closedAt?.atOffset(ZoneOffset.UTC)
            it[closeReason] = reservation.closeReason
            it[rejectionReason] = reservation.rejectionReason
        }
        check(updated == 1)
    }

    override fun find(id: UUID, studentId: UUID?, now: Instant): ReservationView? {
        val status = effectiveStatus(now)
        val rows = views(studentId, status).andWhere { Reservations.id eq id.toKotlinUuid() }.toList()
        return loadViews(rows, status, studentId).singleOrNull()
    }

    override fun list(
        studentId: UUID?,
        statuses: Set<ReservationStatus>,
        page: CatalogPageRequest,
        now: Instant,
    ): CatalogPage<ReservationView> {
        val status = effectiveStatus(now)
        val matches = views(studentId, status).andWhere { status inList statuses }
        val total = matches.count()
        val sortDate = if (statuses.any { it.active }) Reservations.createdAt else Case()
            .When(expiredPickup(now), Reservations.pickupDeadlineAt)
            .Else(Reservations.closedAt)
        val rows = matches.orderBy(sortDate to SortOrder.DESC, Reservations.id to SortOrder.ASC)
            .limit(page.limit).offset(page.offset.toLong()).toList()
        return CatalogPage(loadViews(rows, status, studentId), total, page)
    }

    private fun views(studentId: UUID?, status: Expression<ReservationStatus>): Query {
        val query = Reservations.join(Books, JoinType.INNER, Reservations.bookId, Books.id)
            .join(Users, JoinType.INNER, Reservations.studentId, Users.id)
            .select(Reservations.columns + listOf(
                status,
                Books.title, Books.coverKey, Books.archivedAt,
                Users.lastName, Users.firstName, Users.middleName, Users.grade, Users.classLetter, Users.deletedAt,
            ))
        if (studentId != null) query.andWhere { Reservations.studentId eq studentId.toKotlinUuid() }
        return query
    }

    private fun loadViews(
        rows: List<ResultRow>,
        status: Expression<ReservationStatus>,
        studentId: UUID?,
    ): List<ReservationView> {
        if (rows.isEmpty()) return emptyList()
        val bookIds = rows.map { it[Reservations.bookId] }.distinct()
        val authors = loadBookAuthors(bookIds)
        val javaBookIds = bookIds.map(Uuid::toJavaUuid)
        val favoriteIds = studentId?.let { favorites.findBookIds(it, javaBookIds) }.orEmpty()
        val reviewedIds = studentId?.let { reviews.findBookIds(it, javaBookIds) }.orEmpty()
        return rows.map { row ->
            val bookId = row[Reservations.bookId]
            val reservation = row.toReservation(row[status])
            ReservationView(
                reservation = reservation,
                book = BookBrief(
                    reservation.bookId, row[Books.title], authors.getValue(bookId),
                    row[Books.coverKey], row[Books.archivedAt] != null,
                ),
                student = if (row[Users.deletedAt] != null) DeletedStudentBrief(reservation.studentId) else StudentBrief(
                    reservation.studentId, checkNotNull(row[Users.lastName]), checkNotNull(row[Users.firstName]), row[Users.middleName],
                    checkNotNull(row[Users.grade]).toInt(), checkNotNull(row[Users.classLetter]),
                ),
                isFavorite = reservation.bookId in favoriteIds,
                hasMyReview = reservation.bookId in reviewedIds,
            )
        }
    }

    private fun ResultRow.toReservation(status: ReservationStatus): Reservation {
        val pickup = this[Reservations.pickupDeadlineAt]?.toInstant()
        val expired = this[Reservations.status] == APPROVED && status == COMPLETED
        return Reservation(
            id = this[Reservations.id].toJavaUuid(),
            studentId = this[Reservations.studentId].toJavaUuid(),
            bookId = this[Reservations.bookId].toJavaUuid(),
            status = status,
            requestedDurationDays = this[Reservations.requestedDurationDays],
            createdAt = this[Reservations.createdAt].toInstant(),
            approvedDurationDays = this[Reservations.approvedDurationDays],
            approvedAt = this[Reservations.approvedAt]?.toInstant(),
            pickupDeadlineAt = pickup,
            issuedAt = this[Reservations.issuedAt]?.toInstant(),
            dueAt = this[Reservations.dueAt]?.toInstant(),
            closedAt = if (expired) pickup else this[Reservations.closedAt]?.toInstant(),
            closeReason = if (expired) CloseReason.PICKUP_EXPIRED else this[Reservations.closeReason],
            rejectionReason = this[Reservations.rejectionReason].takeIf { this[Users.deletedAt] == null },
        )
    }
}
