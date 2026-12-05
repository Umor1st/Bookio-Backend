package ru.bookio

import io.ktor.server.testing.TestApplication
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ru.bookio.infrastructure.scheduler.startReservationTransitions

class ReservationTransitionsTest {
    @Test
    fun nextPassRecoversAfterFailureAndApplicationStopCancelsActivePass() = runBlocking {
        var attempts = 0
        val recovered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val worker = CompletableDeferred<Job>()
        val server = TestApplication {
            application {
                worker.complete(startReservationTransitions(interval = 10.milliseconds) {
                    if (++attempts == 1) error("First pass failed")
                    try {
                        recovered.complete(Unit)
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                })
            }
        }

        server.start()
        try {
            withTimeout(5000.milliseconds) { recovered.await() }
        } finally {
            server.stop()
        }
        assertTrue(cancelled.isCompleted)
        assertTrue(worker.await().isCancelled)
        assertTrue(worker.await().isCompleted)
    }
}
