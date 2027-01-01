package fi.severi.overtime

import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingleInstanceTest {
    private val dir: File = Files.createTempDirectory("overtime-instance").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun secondStartHandsItsFileToTheFirst() {
        val received = LinkedBlockingQueue<String>()
        SingleInstance(dir).use { first ->
            assertTrue(first.claim { received += it })
            SingleInstance(dir).use { second ->
                assertFalse(second.claim { })
                val path = "C:\\Lataukset\\Pähkähullu elokuva (2020).mkv"
                assertTrue(second.send(path))
                assertEquals(path, received.poll(2, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun nextStartTakesOverAfterTheFirstCloses() {
        SingleInstance(dir).use { assertTrue(it.claim { }) }
        SingleInstance(dir).use { next ->
            // The address file of the closed one is still there, but nobody answers.
            assertFalse(next.send("C:\\movie.mkv", timeoutMs = 0))
            assertTrue(next.claim { })
        }
    }
}
