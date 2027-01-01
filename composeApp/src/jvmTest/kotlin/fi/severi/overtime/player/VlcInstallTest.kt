package fi.severi.overtime.player

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VlcInstallTest {
    private val root: File = Files.createTempDirectory("overtime-vlc").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    /** A folder with just enough of a libvlc.dll to read its processor type from. */
    private fun vlcFolder(name: String, machine: Int): File = File(root, name).apply {
        mkdirs()
        val dll = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        dll.putInt(0x3C, 0x80).putInt(0x80, 0x4550).putShort(0x84, machine.toShort())
        File(this, "libvlc.dll").writeBytes(dll.array())
    }

    @Test
    fun skips32BitAndEmptyFolders() {
        val x86 = vlcFolder("x86", 0x14C)
        val x64 = vlcFolder("x64", 0x8664)
        assertEquals(x64, VlcInstall.find(listOf(File(root, "nothing"), x86, x64)))
    }

    @Test
    fun saysWhatIsWrong() {
        val none = assertFailsWith<VlcMissingException> { VlcInstall.find(listOf(File(root, "nothing"))) }
        assertContains(none.message!!, "wasn't found")
        val x86 = assertFailsWith<VlcMissingException> { VlcInstall.find(listOf(vlcFolder("x86", 0x14C))) }
        assertContains(x86.message!!, "32-bit")
    }

    /** The real search on a PC with VLC in the usual place (always so on the build machine). */
    @Test
    fun findsTheInstalledVlc() {
        val usual = File(System.getenv("ProgramFiles") ?: return, "VideoLAN\\VLC")
        if (!File(usual, "libvlc.dll").isFile) return
        assertTrue(File(VlcInstall.find(), "libvlccore.dll").isFile)
    }
}
