package fi.severi.overtime.player

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.VersionUtil
import com.sun.jna.platform.win32.WinReg
import java.io.File
import java.io.RandomAccessFile

/** No usable VLC on this PC; the message says what's wrong and what to install. */
class VlcMissingException(message: String) : Exception(message)

/**
 * Finds the VLC installed on the PC, which Overtime plays video with. It has to be VLC 3 (vlcj 4 doesn't
 * work with others) and 64-bit like Overtime itself.
 */
object VlcInstall {
    const val DOWNLOAD_URL = "https://www.videolan.org/vlc/download-windows.html"

    private const val VLC_MAJOR = 3
    private const val PE_HEADER_OFFSET = 0x3CL
    private const val PE_MACHINE_X64 = 0x8664

    /** The VLC folder to use, out of [folders] in order of preference. */
    fun find(folders: List<File> = knownFolders()): File {
        val installed = folders.filter { File(it, "libvlc.dll").isFile }
        val matching = installed.filter { is64Bit(File(it, "libvlc.dll")) }
        // A file whose version can't be read gets the benefit of the doubt.
        matching.firstOrNull { (majorVersion(File(it, "libvlc.dll")) ?: VLC_MAJOR) == VLC_MAJOR }?.let { return it }
        throw VlcMissingException(
            when {
                installed.isEmpty() -> "Overtime plays video with VLC, which wasn't found on this PC. Install VLC 3 (64-bit), then try again."
                matching.isEmpty() -> "The VLC on this PC is the 32-bit version. Overtime needs the 64-bit one: install VLC 3 (64-bit), then try again."
                else -> "The VLC on this PC is version ${majorVersion(File(matching.first(), "libvlc.dll"))}. Overtime needs VLC 3 (64-bit)."
            },
        )
    }

    /** Where VLC's installer says it put VLC, then the usual folders, then PATH. */
    private fun knownFolders(): List<File> {
        val registered = listOf("SOFTWARE\\VideoLAN\\VLC", "SOFTWARE\\WOW6432Node\\VideoLAN\\VLC").mapNotNull { key ->
            runCatching { Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE, key, "InstallDir") }.getOrNull()
        }
        val usual = listOf("ProgramFiles", "ProgramFiles(x86)").mapNotNull { System.getenv(it) }.map { "$it\\VideoLAN\\VLC" }
        val path = System.getenv("PATH").orEmpty().split(File.pathSeparator).map { it.trim('"') }
        return (registered + usual + path).filter { it.isNotBlank() }.map(::File).distinct()
    }

    /** Reads the processor type from the DLL's header. */
    private fun is64Bit(dll: File): Boolean = runCatching {
        RandomAccessFile(dll, "r").use { file ->
            file.seek(PE_HEADER_OFFSET)
            val header = Integer.reverseBytes(file.readInt()).toLong()
            // After the "PE\0\0" signature.
            file.seek(header + 4)
            java.lang.Short.reverseBytes(file.readShort()).toInt() and 0xFFFF == PE_MACHINE_X64
        }
    }.getOrDefault(false)

    private fun majorVersion(dll: File): Int? =
        runCatching { VersionUtil.getFileVersionInfo(dll.path).fileVersionMajor }.getOrNull()
}
