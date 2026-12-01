package dev.aurolink.app.connection

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionStateOrderingTest {

    @Test
    fun `listener callbacks preserve update order across threads`() {
        val firstEntered = CountDownLatch(1)
        val allowFirstToFinish = CountDownLatch(1)
        val secondFinished = CountDownLatch(1)
        val observed = Collections.synchronizedList(mutableListOf<ConnectionPhase>())
        val listener: (ConnectionSnapshot) -> Unit = { snapshot ->
            if (snapshot.phase == ConnectionPhase.ATTACHED) {
                firstEntered.countDown()
                allowFirstToFinish.await()
            }
            observed += snapshot.phase
        }
        assertTrue(
            "Updates need a FIFO queue, not only a dispatch lock",
            ConnectionStateHolder::class.java.declaredFields.any { it.name == "pendingUpdates" },
        )
        ConnectionStateHolder.addListener(listener)
        var first: Thread? = null
        var second: Thread? = null
        try {
            first = Thread {
                ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ATTACHED) }
            }.apply { start() }
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
            second = Thread {
                ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.STREAMING) }
                secondFinished.countDown()
            }.apply { start() }
            secondFinished.await(2, TimeUnit.SECONDS)
            allowFirstToFinish.countDown()
            first.join(2_000)
            second.join(2_000)

            assertEquals(listOf(ConnectionPhase.ATTACHED, ConnectionPhase.STREAMING), observed)
        } finally {
            allowFirstToFinish.countDown()
            first?.join(2_000)
            second?.join(2_000)
            ConnectionStateHolder.removeListener(listener)
            ConnectionStateHolder.update { ConnectionSnapshot() }
        }
    }
}
