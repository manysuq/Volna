package com.volna.player.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestWorkTest {
    @Test
    fun newerRequestInvalidatesAndCancelsOlderWork() = runBlocking {
        val work = LatestWork()
        val entered = CompletableDeferred<Unit>()
        val invalidated = CompletableDeferred<Boolean>()
        val latest = CompletableDeferred<Boolean>()
        work.launch(this) { token ->
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                invalidated.complete(!work.owns(token))
            }
        }
        withTimeout(1_000) { entered.await() }
        work.launch(this) { token -> latest.complete(work.owns(token)) }
        assertTrue(withTimeout(1_000) { invalidated.await() })
        assertTrue(withTimeout(1_000) { latest.await() })
    }

    @Test
    fun clearingEvenACompletedRequestInvalidatesItsToken() = runBlocking {
        val work = LatestWork()
        val token = CompletableDeferred<Long>()
        work.launch(this) { token.complete(it) }
        val completed = withTimeout(1_000) { token.await() }
        assertTrue(work.owns(completed))
        work.cancel()
        assertFalse(work.owns(completed))
    }
}
