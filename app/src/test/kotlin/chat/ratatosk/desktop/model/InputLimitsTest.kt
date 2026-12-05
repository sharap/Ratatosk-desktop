package chat.ratatosk.desktop.model

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InputLimitsTest {
    private val limits = InputLimits(
        maxTextBytes = 10,
        maxFileBytes = 100,
        maxFilesPerMessage = 3,
        mailFileLimitBytes = 50,
        maxLocalNameChars = 5,
    )

    private val dir = Files.createTempDirectory("limits").toFile().apply { deleteOnExit() }

    private fun file(name: String, size: Int) = File(dir, name).apply { writeBytes(ByteArray(size)); deleteOnExit() }

    @Test
    fun textIsCountedInUtf8BytesNotChars() {
        assertEquals(3, limits.textBytes("abc"))
        assertEquals(6, limits.textBytes("абв"))
        assertEquals(4, limits.textBytes("👍"))
    }

    @Test
    fun tooBigFilesAreRejectedAndCountIsCapped() {
        val a = file("a", 10)
        val big = file("big", 101)
        val b = file("b", 100)
        val c = file("c", 1)
        val d = file("d", 1)

        val pick = limits.pickAttachments(listOf(a), listOf(big, b, c, d, a))
        assertEquals(listOf(a, b, c), pick.files)
        assertEquals(listOf(big), pick.tooBig)
        assertEquals(1, pick.overCount)
    }

    @Test
    fun alreadyAttachedFilesAreNotCountedTwice() {
        val a = file("a2", 1)
        val pick = limits.pickAttachments(listOf(a), listOf(a))
        assertEquals(listOf(a), pick.files)
        assertEquals(0, pick.overCount)
    }
}
