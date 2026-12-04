package dev.aurolink.app.diagnostics

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class DiagnosticLoggerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `lines from concurrent writers all reach the exported file in per-writer order`() {
        val context = mock(Context::class.java)
        `when`(context.getExternalFilesDir(null)).thenReturn(tmp.root)
        DiagnosticLogger.clearAll(context)

        val writers = (0 until 4).map { t ->
            Thread { DiagnosticLogger(context, "t$t").let { log -> repeat(500) { log.log("line $it") } } }
        }
        writers.forEach { it.start() }
        writers.forEach { it.join() }

        val lines = DiagnosticLogger(context, "export").latestLogFile().readLines()
        for (t in 0 until 4) {
            val mine = lines.filter { "[t$t] " in it }.map { it.substringAfter("line ").toInt() }
            assertEquals((0 until 500).toList(), mine)
        }
    }

    @Test
    fun `logSync file creation does not deadlock while reportLock is held`() {
        val context = mock(Context::class.java)
        `when`(context.getExternalFilesDir(null)).thenReturn(tmp.root)
        DiagnosticLogger.clearAll(context)

        val reportLock = DiagnosticLogger::class.java.getDeclaredField("reportLock")
            .apply { isAccessible = true }
            .get(null)!!
        val ioLock = DiagnosticLogger::class.java.getDeclaredField("ioLock")
            .apply { isAccessible = true }
            .get(null)!!

        val holdingReportLock = java.util.concurrent.CountDownLatch(1)
        val syncDone = java.util.concurrent.CountDownLatch(1)
        val releaseReportLock = java.util.concurrent.CountDownLatch(1)

        // Thread A simulates clearAll/report holding reportLock and then wanting ioLock.
        val holder = Thread {
            synchronized(reportLock) {
                holdingReportLock.countDown()
                // Give Thread B time to enter writeSync under ioLock and attempt rotation/pruning.
                syncDone.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
                synchronized(ioLock) {
                    // Acquired in canonical order reportLock -> ioLock
                }
                releaseReportLock.countDown()
            }
        }.apply { isDaemon = true; start() }

        org.junit.Assert.assertTrue(holdingReportLock.await(1, java.util.concurrent.TimeUnit.SECONDS))

        // Thread B calls logSync on a fresh log file (which triggers file creation + pruneOldFiles).
        val writerThread = Thread {
            DiagnosticLogger(context, "fatal").logSync("FATAL crash while reportLock held")
            syncDone.countDown()
        }.apply { isDaemon = true; start() }

        val completed = syncDone.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) &&
            releaseReportLock.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        holder.join(500)
        writerThread.join(500)

        org.junit.Assert.assertTrue("Deadlock detected between ioLock and reportLock", completed)
    }

    @Test
    fun `latestLogFile exports final tail lines even when async log queue overflows`() {
        val context = mock(Context::class.java)
        `when`(context.getExternalFilesDir(null)).thenReturn(tmp.root)
        DiagnosticLogger.clearAll(context)

        val logger = DiagnosticLogger(context, "flood")
        // Pause disk writes momentarily by holding ioLock while saturating the queue past 4096 entries.
        val ioLock = DiagnosticLogger::class.java.getDeclaredField("ioLock")
            .apply { isAccessible = true }
            .get(null)!!
        val sentinel = "FINAL_EXPORT_SENTINEL_99999"

        val exportResult = java.util.concurrent.atomic.AtomicReference<String>("")
        val exportDone = java.util.concurrent.CountDownLatch(1)
        val startedAt = System.currentTimeMillis()

        synchronized(ioLock) {
            repeat(5_000) { i -> logger.log("burst line $i") }
            logger.log(sentinel)
        }

        // Start a concurrent flooder while exporting so DiscardOldestPolicy would evict a submitted flush task.
        val stopFlood = java.util.concurrent.atomic.AtomicBoolean(false)
        val flooder = Thread {
            var n = 0
            while (!stopFlood.get() && n < 6_000) {
                logger.log("concurrent flood ${n++}")
            }
        }.apply { isDaemon = true; start() }

        val exporter = Thread {
            exportResult.set(logger.latestLogFile().readText())
            exportDone.countDown()
        }.apply { isDaemon = true; start() }

        val finished = exportDone.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        stopFlood.set(true)
        flooder.join(1_000)
        exporter.join(1_000)
        val elapsedMs = System.currentTimeMillis() - startedAt

        org.junit.Assert.assertTrue("latestLogFile timed out or hung (${elapsedMs}ms)", finished)
        org.junit.Assert.assertTrue(
            "Expected exported log to contain sentinel line even after queue overflow",
            exportResult.get().contains(sentinel),
        )
    }
}
