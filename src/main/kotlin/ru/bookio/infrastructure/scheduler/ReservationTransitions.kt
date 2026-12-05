package ru.bookio.infrastructure.scheduler

import io.ktor.server.application.Application
import io.ktor.server.application.log
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal fun Application.startReservationTransitions(
    interval: Duration = 1.minutes,
    runPass: suspend () -> Unit,
) = launch {
    while (isActive) {
        try {
            runPass()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log.error("Failed to apply reservation deadline transitions", error)
        }
        delay(interval)
    }
}
