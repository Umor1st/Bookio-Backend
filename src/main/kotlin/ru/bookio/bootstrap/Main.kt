package ru.bookio.bootstrap

import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import kotlinx.serialization.json.Json
import ru.bookio.application.auth.AuthService
import ru.bookio.application.auth.DeleteOwnAccount
import ru.bookio.application.books.BookCoverService
import ru.bookio.application.books.BookService
import ru.bookio.application.favorites.FavoriteService
import ru.bookio.application.reservations.ReservationService
import ru.bookio.application.reviews.ReviewService
import ru.bookio.application.students.StudentService
import ru.bookio.infrastructure.database.*
import ru.bookio.infrastructure.scheduler.startReservationTransitions
import ru.bookio.infrastructure.security.BCryptPasswordHasher
import ru.bookio.infrastructure.security.SecureTokens
import ru.bookio.infrastructure.storage.FileBookCoverStorage
import ru.bookio.infrastructure.storage.WebpBookCoverEncoder
import ru.bookio.presentation.routes.*
import java.time.Clock
import kotlin.system.exitProcess

fun Application.configureServer(
    auth: AuthService,
    limiter: AuthRateLimiter = AuthRateLimiter(Clock.systemUTC()),
    trustedProxyAddress: String? = null,
    students: StudentService? = null,
    books: BookService? = null,
    covers: BookCoverService? = null,
    publicOrigin: String = "http://localhost:8080",
    reservations: ReservationService? = null,
    favorites: FavoriteService? = null,
    reviews: ReviewService? = null,
    deleteAccount: DeleteOwnAccount? = null,
) {
    install(ContentNegotiation) { json(Json { explicitNulls = true; encodeDefaults = true }) }
    installApiErrors()
    healthRoutes()
    legalRoutes()
    authRoutes(auth, limiter, trustedProxyAddress, deleteAccount)
    if (students != null) studentRoutes(auth, students)
    if (books != null) bookRoutes(auth, books, covers, publicOrigin)
    if (reservations != null) reservationRoutes(auth, reservations, publicOrigin)
    if (favorites != null) favoriteRoutes(auth, favorites, publicOrigin)
    if (reviews != null) reviewRoutes(auth, reviews)
}
fun main(args: Array<String>) {
    val env = System.getenv()
    when {
        args.isEmpty() -> startServer(AppConfig.fromEnvironment(env))
        args.contentEquals(arrayOf("create-librarian")) -> exitProcess(runCreateLibrarian(env))
        args.contentEquals(arrayOf("update-librarian")) -> exitProcess(runUpdateLibrarian(env))
        args.contentEquals(arrayOf("update-student")) -> exitProcess(runUpdateStudent(env))
        args.contentEquals(arrayOf("seed-demo")) -> exitProcess(runDemoSeed(env))
        args.size == 2 && args[0] == "seed-catalog" -> exitProcess(runCatalogSeed(env, args[1]))
        else -> {
            System.err.println("Использование: Bookio-Backend [create-librarian|update-librarian|update-student|seed-demo|seed-catalog <папка PNG>]")
            exitProcess(2)
        }
    }
}

private fun startServer(config: AppConfig) {
    DatabaseConnection.open(config.database).use { connection ->
        val repository = PostgresAuthRepository(connection.database)
        val clock = Clock.systemUTC()
        val passwords = BCryptPasswordHasher()
        val tokens = SecureTokens()
        val auth = AuthService(repository, passwords, tokens, clock)
        val students = StudentService(repository, clock)
        val bookRepository = PostgresBookRepository(connection.database)
        val favoriteRepository = PostgresFavoriteRepository(bookRepository)
        val reviewRepository = PostgresReviewRepository()
        val reservationRepository = PostgresReservationRepository(favoriteRepository, reviewRepository)
        val books = BookService(bookRepository, favoriteRepository, clock, reservationRepository, reviewRepository)
        val reservations = ReservationService(bookRepository, reservationRepository, clock, repository)
        val favorites = FavoriteService(bookRepository, favoriteRepository, clock, repository)
        val reviews = ReviewService(bookRepository, reservationRepository, reviewRepository, clock, repository)
        val deleteAccount = DeleteOwnAccount(repository, bookRepository, reservationRepository, passwords, tokens, clock)
        val covers = BookCoverService(bookRepository, FileBookCoverStorage(config.coverStoragePath), WebpBookCoverEncoder(), clock)
        embeddedServer(Netty, port = config.port, host = "0.0.0.0") {
            configureServer(
                auth, trustedProxyAddress = config.authTrustedProxyAddress,
                students = students, books = books, covers = covers, publicOrigin = config.publicOrigin,
                reservations = reservations, favorites = favorites, reviews = reviews, deleteAccount = deleteAccount,
            )
            startReservationTransitions(runPass = reservations::applyDueTransitions)
        }.start(wait = true)
    }
}
