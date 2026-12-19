package oukki.nyx.adb

import android.content.Context
import android.util.Log
import io.github.muntashirakon.adb.AdbStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Localhost-only bridge: Termux pty (nc → 127.0.0.1) ↔ adb shell AdbStream.
 *
 * @param rootFirst if true: send root: first (adbd restarts as uid 0), then reconnect and open shell
 */
class ShellBridge(
    private val context: Context,
    private val rootFirst: Boolean,
    private val sizeProvider: () -> Pair<Int, Int>?
) {
    val token: String = UUID.randomUUID().toString()

    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).also {
        it.soTimeout = 20_000
    }
    val port: Int get() = server.localPort

    private val listening = CountDownLatch(1)
    private val closed = AtomicBoolean(false)
    private val shellAcquired = AtomicBoolean(false)

    @Volatile private var socket: Socket? = null
    @Volatile private var stream: AdbStream? = null
    @Volatile private var v2 = false

    private val writeQueue = LinkedBlockingQueue<ByteArray>(512)
    private val writerStarted = AtomicBoolean(false)

    fun start() {
        thread(name = "nyx-bridge", isDaemon = true) {
            try {
                listening.countDown()
                serve()
            } catch (_: SocketTimeoutException) {
                if (!closed.get()) say("bridge: timeout waiting for client")
            } catch (_: java.io.EOFException) {
            } catch (e: Exception) {
                if (!closed.get()) {
                    Log.e(TAG, "serve", e)
                    say(context.getString(R.string.msg_error, e.message ?: e.javaClass.simpleName))
                }
            } finally {
                close()
            }
        }
    }

    fun awaitListening(timeoutMs: Long = 3000): Boolean {
        return try {
            listening.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
    }

    private fun ensureWriter() {
        if (!writerStarted.compareAndSet(false, true)) return
        thread(name = "nyx-bridge-out", isDaemon = true) {
            while (!closed.get()) {
                val frame = try {
                    writeQueue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                } catch (_: InterruptedException) {
                    break
                }
                val s = stream ?: continue
                try {
                    s.openOutputStream().apply {
                        write(frame)
                        flush()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "writer end: ${e.message}")
                    break
                }
            }
        }
    }

    private fun serve() {
        if (closed.get()) return
        val client = try {
            server.accept()
        } catch (e: Exception) {
            if (closed.get()) return
            throw e
        }
        if (closed.get()) {
            try { client.close() } catch (_: Exception) {}
            return
        }
        socket = client
        try { server.close() } catch (_: Exception) {}

        client.soTimeout = 0
        val input = client.getInputStream()
        if (readLine(input) != token) {
            close()
            return
        }

        say(context.getString(R.string.msg_connecting))
        NyxAdb.ensureConnected(context)

        if (rootFirst) {
            say(context.getString(R.string.msg_root))
            val reply = try {
                NyxAdb.service(context, "root:")
            } catch (_: Exception) {
                ""
            }
            if (reply.isNotEmpty()) say("[adbd] $reply")
            // adbd restarts — must drop old connection even with liveShells counter
            NyxAdb.forceDisconnect(context)
            Thread.sleep(1500)
            var lastError: Exception? = null
            var ok = false
            repeat(12) {
                if (closed.get()) return
                try {
                    NyxAdb.ensureConnected(context)
                    ok = true
                    return@repeat
                } catch (e: Exception) {
                    lastError = e
                    Thread.sleep(500)
                }
            }
            if (!ok) throw lastError ?: IOException("reconnect failed after root:")
        }

        if (closed.get()) return

        val manager = NyxAdb.manager(context)
        val opened: AdbStream = try {
            val s = manager.openStream("shell,v2,TERM=xterm-256color,pty:")
            v2 = true
            s
        } catch (_: Exception) {
            v2 = false
            manager.openStream("shell:")
        }
        stream = opened

        if (shellAcquired.compareAndSet(false, true)) {
            NyxAdb.acquireShell()
        }

        ensureWriter()
        say(context.getString(R.string.msg_connected))

        try {
            val size = sizeProvider()
            if (size != null) {
                val rows = size.first
                val cols = size.second
                if (rows > 0 && cols > 0) enqueueWindowSize(rows, cols)
            }
        } catch (_: Exception) {
        }

        thread(name = "nyx-bridge-in", isDaemon = true) {
            try {
                val buffer = ByteArray(2048)
                while (!closed.get()) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    sendInput(buffer, n)
                }
            } catch (e: Exception) {
                if (!closed.get()) Log.w(TAG, "in: ${e.message}")
            } finally {
                close()
            }
        }

        val out = client.getOutputStream()
        val adbIn = DataInputStream(opened.openInputStream())
        try {
            if (v2) {
                while (!closed.get()) {
                    val id = adbIn.readUnsignedByte()
                    val length = Integer.reverseBytes(adbIn.readInt())
                    if (length < 0 || length > 1_000_000) break
                    val data = ByteArray(length)
                    adbIn.readFully(data)
                    when (id) {
                        ID_STDOUT, ID_STDERR -> {
                            out.write(data)
                            out.flush()
                        }
                        ID_EXIT -> break
                    }
                }
            } else {
                val buffer = ByteArray(4096)
                while (!closed.get()) {
                    val n = adbIn.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    out.flush()
                }
            }
        } catch (e: Exception) {
            if (!closed.get()) Log.w(TAG, "out: ${e.message}")
        }
    }

    fun resize(rows: Int, columns: Int) {
        if (!v2 || closed.get() || stream == null) return
        if (rows <= 0 || columns <= 0) return
        enqueueWindowSize(rows, columns)
    }

    private fun enqueueWindowSize(rows: Int, columns: Int) {
        val payload = "${rows}x$columns,0x0".toByteArray()
        enqueueFrame(ID_WINDOW_SIZE, payload, payload.size, dropIfFull = true)
    }

    private fun sendInput(data: ByteArray, length: Int) {
        if (closed.get()) return
        if (v2) {
            enqueueFrame(ID_STDIN, data, length, dropIfFull = false)
        } else {
            val copy = data.copyOf(length)
            val s = stream ?: return
            try {
                s.openOutputStream().apply {
                    write(copy)
                    flush()
                }
            } catch (_: IOException) {
            }
        }
    }

    private fun enqueueFrame(id: Int, data: ByteArray, length: Int, dropIfFull: Boolean) {
        val frame = ByteArray(5 + length)
        frame[0] = id.toByte()
        frame[1] = (length and 0xFF).toByte()
        frame[2] = ((length shr 8) and 0xFF).toByte()
        frame[3] = ((length shr 16) and 0xFF).toByte()
        frame[4] = ((length shr 24) and 0xFF).toByte()
        System.arraycopy(data, 0, frame, 5, length)
        if (dropIfFull) {
            if (!writeQueue.offer(frame)) {
                writeQueue.poll()
                writeQueue.offer(frame)
            }
        } else {
            try {
                writeQueue.put(frame)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun say(text: String) {
        try {
            val out = socket?.getOutputStream() ?: return
            out.write("\r\n$text\r\n".toByteArray())
            out.flush()
        } catch (_: Exception) {
        }
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (sb.length < 128) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString().trim()
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        listening.countDown()
        writeQueue.clear()
        try { server.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        try { stream?.close() } catch (_: Exception) {}
        socket = null
        stream = null
        if (shellAcquired.compareAndSet(true, false)) {
            NyxAdb.releaseShell()
        }
    }

    private companion object {
        const val TAG = "NyxADB"
        const val ID_STDIN = 0
        const val ID_STDOUT = 1
        const val ID_STDERR = 2
        const val ID_EXIT = 3
        const val ID_WINDOW_SIZE = 5
    }
}
