package dev.aurolink.app.link

import dev.aurolink.app.diagnostics.DiagnosticLogger
import dev.aurolink.app.usb.UsbAccessoryConnection
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class AdbTransportInterruptionTest {

    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null
    private var worker: Thread? = null

    @Before
    fun captureTransportCrashes() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (thread.name == "AdbTransport") uncaught += error
        }
    }

    @After
    fun restoreCrashHandler() {
        worker?.interrupt()
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
    }

    @Test
    fun `stop during the initial settle sleep is a clean shutdown`() {
        val transport = transport()

        transport.start()
        worker = worker(transport)
        transport.stop("test stop")

        awaitWorkerExit()
        assertTrue("interruption escaped the transport thread: $uncaught", uncaught.isEmpty())
    }

    @Test
    fun `stop during a zero kick retry sleep is a clean shutdown`() {
        val firstWrite = CountDownLatch(1)
        val output = mock(FileOutputStream::class.java)
        doAnswer {
            firstWrite.countDown()
            throw IOException("accessory unplugged")
        }.`when`(output).write(any(ByteArray::class.java))
        val transport = transport(output)

        transport.start()
        worker = worker(transport)
        assertTrue("zero kick was not attempted", firstWrite.await(2, TimeUnit.SECONDS))
        transport.stop("test stop")

        awaitWorkerExit()
        assertTrue("interruption escaped the transport thread: $uncaught", uncaught.isEmpty())
    }

    private fun transport(output: FileOutputStream = mock(FileOutputStream::class.java)): AdbTransport {
        val connection = mock(UsbAccessoryConnection::class.java)
        `when`(connection.output).thenReturn(output)
        `when`(connection.input).thenReturn(mock(FileInputStream::class.java))
        return AdbTransport(
            connection,
            mock(DiagnosticLogger::class.java),
            { null },
            {},
        )
    }

    private fun worker(transport: AdbTransport): Thread =
        AdbTransport::class.java.getDeclaredField("readThread").apply { isAccessible = true }.get(transport) as Thread

    private fun awaitWorkerExit() {
        worker!!.join(2_000)
        assertFalse("transport thread did not exit", worker!!.isAlive)
    }
}
