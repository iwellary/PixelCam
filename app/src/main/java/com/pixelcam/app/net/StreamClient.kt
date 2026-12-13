package com.pixelcam.app.net

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Одно подключение зрителя к камере. Объект одноразовый: для повтора создаётся новый. */
class StreamClient(
    private val address: InetAddress,
    private val port: Int,
    private val pin: String,
    private val listener: Listener,
    private val isAllowedPeer: (InetAddress) -> Boolean = { LanUtils.isLanPeer(it) },
) {
    enum class Error { NOT_LOCAL, NETWORK, BAD_PIN, LOCKED, BUSY, INCOMPATIBLE }

    /** Все методы вызываются из сетевого потока. */
    interface Listener {
        fun onConnected(cameraName: String)
        fun onFrame(frame: Frame)
        fun onStatus(status: CameraStatus)
        fun onDisconnected(error: Error)
    }

    private val commands = LinkedBlockingQueue<Command>()
    private val socket = Socket()
    @Volatile private var stopped = false

    fun start() {
        thread(name = "pixelcam-reader") { run() }
    }

    /** После stop() слушатель больше не получает событий. */
    fun stop() {
        stopped = true
        try {
            socket.close()
        } catch (e: IOException) {
            // уже закрыт
        }
    }

    fun send(command: Command) {
        commands.offer(command)
    }

    private fun run() {
        var error = Error.NETWORK
        try {
            if (!isAllowedPeer(address)) {
                error = Error.NOT_LOCAL
                return
            }
            socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
            socket.tcpNoDelay = true
            socket.soTimeout = READ_TIMEOUT_MS
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

            if (input.readInt() != Protocol.MAGIC || input.readUnsignedByte() != Protocol.VERSION) {
                error = Error.INCOMPATIBLE
                return
            }
            val nonce = ByteArray(Protocol.NONCE_SIZE)
            input.readFully(nonce)
            output.writeInt(Protocol.MAGIC)
            output.writeByte(Protocol.VERSION)
            output.write(Protocol.authCode(pin, nonce))
            output.flush()

            when (input.readUnsignedByte()) {
                Protocol.AUTH_OK -> Unit
                Protocol.AUTH_BAD_PIN -> {
                    error = Error.BAD_PIN
                    return
                }
                Protocol.AUTH_LOCKED -> {
                    error = Error.LOCKED
                    return
                }
                Protocol.AUTH_BUSY -> {
                    error = Error.BUSY
                    return
                }
                else -> {
                    error = Error.INCOMPATIBLE
                    return
                }
            }
            val name = input.readUTF()
            if (stopped) return
            listener.onConnected(name)
            startWriter(output)
            readLoop(input)
        } catch (e: IOException) {
            error = Error.NETWORK
        } finally {
            val notify = !stopped
            stop()
            if (notify) listener.onDisconnected(error)
        }
    }

    private fun readLoop(input: DataInputStream) {
        while (!stopped) {
            when (input.readUnsignedByte()) {
                Protocol.MSG_FRAME -> {
                    val frame = Protocol.readFrame(input)
                    if (!stopped) listener.onFrame(frame)
                }
                Protocol.MSG_STATUS -> {
                    val status = Protocol.readStatus(input)
                    if (!stopped) listener.onStatus(status)
                }
                Protocol.MSG_PONG -> Unit
                else -> throw IOException("Unknown message")
            }
        }
    }

    /** Отправляет команды, а в простое шлёт ping, чтобы камера не закрыла соединение. */
    private fun startWriter(output: DataOutputStream) {
        thread(name = "pixelcam-commands") {
            try {
                while (!stopped) {
                    val command = commands.poll(PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
                    if (command == null) {
                        output.writeByte(Protocol.CMD_PING)
                    } else {
                        Protocol.writeCommand(output, command)
                    }
                    output.flush()
                }
            } catch (e: IOException) {
                // Поток чтения заметит разрыв и сообщит слушателю.
                try {
                    socket.close()
                } catch (ignored: IOException) {
                    // уже закрыт
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 10_000
        const val PING_INTERVAL_MS = 3_000L
    }
}
