package com.pixelcam.app.net

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Сервер на телефоне-камере. Каждый зритель получает только самый свежий кадр:
 * если сеть не успевает, старые кадры отбрасываются и задержка не накапливается.
 */
class StreamServer(
    private val requestedPort: Int,
    private val pin: String,
    private val serverName: String,
    private val listener: Listener,
    private val isAllowedPeer: (InetAddress) -> Boolean = { LanUtils.isLanPeer(it) },
) {
    interface Listener {
        /** Вызывается из сетевых потоков. */
        fun onViewerCountChanged(count: Int)
        fun onCommand(command: Command)
    }

    private val random = SecureRandom()
    private val sessions = CopyOnWriteArrayList<Session>()
    private val connections = CopyOnWriteArrayList<Socket>()
    private val failures = HashMap<String, MutableList<Long>>()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var lastStatus = CameraStatus()

    val viewerCount: Int get() = sessions.size

    /** Возвращает фактический порт. Если нужный занят, выбирается свободный. */
    @Throws(IOException::class)
    fun start(): Int {
        val socket = try {
            bind(requestedPort)
        } catch (e: IOException) {
            bind(0)
        }
        serverSocket = socket
        running = true
        thread(name = "pixelcam-accept") { acceptLoop(socket) }
        return socket.localPort
    }

    private fun bind(port: Int): ServerSocket {
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        return socket
    }

    fun stop() {
        running = false
        closeQuietly { serverSocket?.close() }
        serverSocket = null
        for (session in sessions) session.close()
        for (socket in connections) closeQuietly { socket.close() }
    }

    fun publishFrame(frame: Frame) {
        for (session in sessions) session.offerFrame(frame)
    }

    fun publishStatus(status: CameraStatus) {
        lastStatus = status
        for (session in sessions) session.offerStatus(status)
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                break
            }
            val peer = socket.inetAddress
            if (peer == null || !isAllowedPeer(peer) || connections.size >= MAX_CONNECTIONS) {
                closeQuietly { socket.close() }
                continue
            }
            connections.add(socket)
            thread(name = "pixelcam-client") { serve(socket) }
        }
    }

    private fun serve(socket: Socket) {
        var session: Session? = null
        try {
            socket.tcpNoDelay = true
            socket.sendBufferSize = 256 * 1024
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))

            session = authenticate(socket, input, output) ?: return
            socket.soTimeout = IDLE_TIMEOUT_MS
            listener.onViewerCountChanged(sessions.size)
            session.offerStatus(lastStatus)
            session.startWriter()
            readCommands(session, input)
        } catch (e: IOException) {
            // Зритель отключился: это штатная ситуация.
        } finally {
            session?.let {
                it.close()
                if (sessions.remove(it) && running) listener.onViewerCountChanged(sessions.size)
            }
            connections.remove(socket)
            closeQuietly { socket.close() }
        }
    }

    private fun authenticate(socket: Socket, input: DataInputStream, output: DataOutputStream): Session? {
        val nonce = ByteArray(Protocol.NONCE_SIZE).also { random.nextBytes(it) }
        output.writeInt(Protocol.MAGIC)
        output.writeByte(Protocol.VERSION)
        output.write(nonce)
        output.flush()

        if (input.readInt() != Protocol.MAGIC || input.readUnsignedByte() != Protocol.VERSION) return null
        val answer = ByteArray(Protocol.MAC_SIZE)
        input.readFully(answer)

        val host = socket.inetAddress.hostAddress ?: return null
        var session: Session? = null
        val result = synchronized(failures) {
            when {
                isLocked(host) -> Protocol.AUTH_LOCKED
                !MessageDigest.isEqual(answer, Protocol.authCode(pin, nonce)) -> {
                    failures.getOrPut(host) { mutableListOf() }.add(System.currentTimeMillis())
                    Protocol.AUTH_BAD_PIN
                }
                sessions.size >= MAX_VIEWERS -> Protocol.AUTH_BUSY
                else -> {
                    failures.remove(host)
                    session = Session(socket, output).also { sessions.add(it) }
                    Protocol.AUTH_OK
                }
            }
        }
        try {
            output.writeByte(result)
            if (result == Protocol.AUTH_OK) output.writeUTF(serverName)
            output.flush()
        } catch (e: IOException) {
            session?.let { sessions.remove(it) }
            throw e
        }
        return session
    }

    /** Защита от перебора PIN: после нескольких ошибок адрес блокируется на минуту. */
    private fun isLocked(host: String): Boolean {
        val limit = System.currentTimeMillis() - LOCK_WINDOW_MS
        val iterator = failures.values.iterator()
        while (iterator.hasNext()) {
            val times = iterator.next()
            times.removeAll { it < limit }
            if (times.isEmpty()) iterator.remove()
        }
        val total = failures.values.sumOf { it.size }
        return (failures[host]?.size ?: 0) >= MAX_FAILURES_PER_HOST || total >= MAX_FAILURES_TOTAL
    }

    private fun readCommands(session: Session, input: DataInputStream) {
        while (running) {
            when (input.readUnsignedByte()) {
                Protocol.CMD_PING -> session.offerPong()
                Protocol.CMD_TORCH -> listener.onCommand(Command.Torch(input.readBoolean()))
                Protocol.CMD_SWITCH -> listener.onCommand(Command.SwitchCamera)
                Protocol.CMD_ZOOM -> listener.onCommand(Command.Zoom(input.readInt()))
                else -> throw IOException("Unknown command")
            }
        }
    }

    private class Session(private val socket: Socket, private val output: DataOutputStream) {
        private val lock = Object()
        private var frame: Frame? = null
        private var status: CameraStatus? = null
        private var pong = false
        private var closed = false

        fun offerFrame(value: Frame) = synchronized(lock) {
            frame = value
            lock.notifyAll()
        }

        fun offerStatus(value: CameraStatus) = synchronized(lock) {
            status = value
            lock.notifyAll()
        }

        fun offerPong() = synchronized(lock) {
            pong = true
            lock.notifyAll()
        }

        fun close() {
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
            try {
                socket.close()
            } catch (e: IOException) {
                // уже закрыт
            }
        }

        /** Только этот поток пишет в сокет после рукопожатия. */
        fun startWriter() {
            thread(name = "pixelcam-writer") {
                try {
                    while (true) {
                        var nextFrame: Frame? = null
                        var nextStatus: CameraStatus? = null
                        var nextPong = false
                        synchronized(lock) {
                            while (!closed && frame == null && status == null && !pong) lock.wait()
                            if (closed) return@thread
                            nextFrame = frame
                            nextStatus = status
                            nextPong = pong
                            frame = null
                            status = null
                            pong = false
                        }
                        if (nextPong) output.writeByte(Protocol.MSG_PONG)
                        nextStatus?.let { Protocol.writeStatus(output, it) }
                        nextFrame?.let { Protocol.writeFrame(output, it) }
                        output.flush()
                    }
                } catch (e: IOException) {
                    close()
                } catch (e: InterruptedException) {
                    close()
                }
            }
        }
    }

    private inline fun closeQuietly(block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            // игнорируем ошибку закрытия
        }
    }

    companion object {
        const val MAX_VIEWERS = 4
        private const val MAX_CONNECTIONS = 8
        private const val HANDSHAKE_TIMEOUT_MS = 5_000
        private const val IDLE_TIMEOUT_MS = 15_000
        private const val LOCK_WINDOW_MS = 60_000L
        private const val MAX_FAILURES_PER_HOST = 5
        private const val MAX_FAILURES_TOTAL = 20
    }
}
