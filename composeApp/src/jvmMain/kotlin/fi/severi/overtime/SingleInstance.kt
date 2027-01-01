package fi.severi.overtime

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileLock
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Lets a video opened from Windows ("Open with", or a finished download in the browser) play in the
 * Overtime that's already running instead of a second window.
 *
 * The first Overtime to start holds a lock file in [dir] and listens on a loopback port; the port and a
 * random token are in a file next to the lock, so only programs of the same user can reach it. Windows
 * releases the lock when the process ends, however it ends. Starting Overtime without a file still
 * opens another window.
 */
class SingleInstance(private val dir: File) : AutoCloseable {
    private val addressFile = File(dir, "instance.txt")
    private var lockFile: RandomAccessFile? = null
    private var lock: FileLock? = null
    private var server: ServerSocket? = null

    /** Becomes the one that receives files, handing them to [onFile]. False when another Overtime already is. */
    fun claim(onFile: (String) -> Unit): Boolean = runCatching {
        val file = RandomAccessFile(File(dir, "instance.lock"), "rw")
        // Throws instead of returning null when the lock is held inside this same process (tests).
        val held = runCatching { file.channel.tryLock() }.getOrNull()
        if (held == null) {
            file.close()
            return false
        }
        lockFile = file
        lock = held
        val socket = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        server = socket
        val token = UUID.randomUUID().toString()
        addressFile.writeText("${socket.localPort} $token ${ProcessHandle.current().pid()}")
        thread(name = "open-file", isDaemon = true) {
            while (!socket.isClosed) runCatching { socket.accept().use { receive(it, token, onFile) } }
        }
        true
    }.getOrDefault(false)

    private fun receive(client: Socket, token: String, onFile: (String) -> Unit) {
        client.soTimeout = REPLY_TIMEOUT_MS
        val input = DataInputStream(client.getInputStream())
        if (input.readUTF() != token) return
        onFile(input.readUTF())
        DataOutputStream(client.getOutputStream()).writeBoolean(true)
    }

    /**
     * Hands [path] to the running Overtime. Keeps trying for a moment, since that one may itself be just
     * starting. False if it never answered; the caller then opens the file itself.
     */
    fun send(path: String, timeoutMs: Long = SEND_TIMEOUT_MS): Boolean {
        val giveUpAt = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (runCatching { trySend(path) }.getOrDefault(false)) return true
            if (System.currentTimeMillis() >= giveUpAt) return false
            Thread.sleep(RETRY_MS)
        }
    }

    private fun trySend(path: String): Boolean {
        val (port, token, pid) = addressFile.readText().split(' ')
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port.toInt()), REPLY_TIMEOUT_MS)
            socket.soTimeout = REPLY_TIMEOUT_MS
            // Windows only lets the program the user just started come to the front; pass that right on.
            TitleBar.allowForeground(pid.toLong())
            val output = DataOutputStream(socket.getOutputStream())
            output.writeUTF(token)
            output.writeUTF(path)
            return DataInputStream(socket.getInputStream()).readBoolean()
        }
    }

    override fun close() {
        runCatching { server?.close() }
        runCatching { lock?.release() }
        runCatching { lockFile?.close() }
    }

    private companion object {
        const val REPLY_TIMEOUT_MS = 2_000
        const val SEND_TIMEOUT_MS = 4_000L
        const val RETRY_MS = 150L
    }
}
