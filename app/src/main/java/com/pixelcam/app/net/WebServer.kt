package com.pixelcam.app.net

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Просмотр из браузера (например, Safari на iPhone) без установки приложения.
 * Страница по очереди запрашивает свежие кадры, поэтому задержка не накапливается.
 */
class WebServer(
    private val requestedPort: Int,
    private val pin: String,
    private val page: String,
    private val onCommand: (Command) -> Unit,
    private val isAllowedPeer: (InetAddress) -> Boolean = { LanUtils.isLanPeer(it) },
) {
    private val lock = Object()
    private var frame: Frame? = null
    private var sequence = 0L
    @Volatile private var status = CameraStatus()
    @Volatile private var lastRequestAt = 0L
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val connections = AtomicInteger()
    private val tokens = HashSet<String>()
    private val failures = ArrayList<Long>()
    private val random = SecureRandom()

    /** true, пока хотя бы один браузер запрашивает кадры. */
    val active: Boolean get() = System.currentTimeMillis() - lastRequestAt < ACTIVE_MS

    @Throws(IOException::class)
    fun start(): Int {
        val socket = try {
            bind(requestedPort)
        } catch (e: IOException) {
            bind(0)
        }
        serverSocket = socket
        running = true
        thread(name = "pixelcam-web") {
            while (running) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                if (!isAllowedPeer(client.inetAddress) || connections.get() >= MAX_CONNECTIONS) {
                    close(client)
                    continue
                }
                connections.incrementAndGet()
                thread(name = "pixelcam-web-client") {
                    try {
                        client.soTimeout = 5_000
                        handle(client)
                    } catch (e: IOException) {
                        // браузер закрыл соединение
                    } finally {
                        connections.decrementAndGet()
                        close(client)
                    }
                }
            }
        }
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
        try {
            serverSocket?.close()
        } catch (e: IOException) {
            // уже закрыт
        }
        synchronized(lock) { lock.notifyAll() }
    }

    fun publishFrame(value: Frame) = synchronized(lock) {
        frame = value
        sequence++
        lock.notifyAll()
    }

    fun publishStatus(value: CameraStatus) {
        status = value
    }

    private fun handle(client: Socket) {
        val input = BufferedInputStream(client.getInputStream())
        val request = readLine(input).split(" ")
        if (request.size < 2) return
        val method = request[0]
        val path = request[1].substringBefore('?')
        val query = parseForm(request[1].substringAfter('?', ""))

        var cookie = ""
        var length = 0
        for (i in 0 until MAX_HEADERS) {
            val line = readLine(input)
            if (line.isEmpty()) break
            val name = line.substringBefore(':').trim().lowercase()
            val value = line.substringAfter(':').trim()
            if (name == "cookie") cookie = value
            if (name == "content-length") length = value.toIntOrNull() ?: 0
        }
        if (length !in 0..MAX_BODY) return
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(body, read, length - read)
            if (count < 0) return
            read += count
        }

        if (method == "GET" && path == "/") {
            respond(client, "200 OK", "text/html; charset=utf-8", page.toByteArray())
            return
        }
        if (method == "POST" && path == "/login") {
            login(client, parseForm(String(body))["pin"].orEmpty())
            return
        }
        if (!authorized(cookie)) {
            respond(client, "401 Unauthorized")
            return
        }
        when {
            method == "GET" && path == "/frame" -> sendFrame(client, query["after"]?.toLongOrNull() ?: 0L)
            method == "GET" && path == "/status" -> sendStatus(client)
            method == "POST" && path == "/command" -> {
                query["torch"]?.let { onCommand(Command.Torch(it == "1")) }
                query["zoom"]?.toIntOrNull()?.let { onCommand(Command.Zoom(it)) }
                if (query["switch"] == "1") onCommand(Command.SwitchCamera)
                respond(client, "204 No Content")
            }
            else -> respond(client, "404 Not Found")
        }
    }

    private fun login(client: Socket, attempt: String) {
        var token: String? = null
        var locked = false
        synchronized(tokens) {
            val now = System.currentTimeMillis()
            failures.removeAll { it < now - LOCK_MS }
            if (failures.size >= MAX_FAILURES) {
                locked = true
            } else if (MessageDigest.isEqual(attempt.toByteArray(), pin.toByteArray())) {
                val bytes = ByteArray(16).also { random.nextBytes(it) }
                token = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                if (tokens.size >= MAX_TOKENS) tokens.clear()
                tokens.add(token!!)
            } else {
                failures.add(now)
            }
        }
        when {
            locked -> respond(client, "429 Too Many Requests")
            token == null -> respond(client, "401 Unauthorized")
            else -> respond(
                client, "204 No Content",
                extra = "Set-Cookie: pixelcam=$token; Path=/; HttpOnly; SameSite=Strict\r\n",
            )
        }
    }

    private fun authorized(cookie: String): Boolean {
        val values = cookie.split(";").map { it.trim() }.filter { it.startsWith("pixelcam=") }
        return synchronized(tokens) { values.any { it.substringAfter('=') in tokens } }
    }

    /** Ждёт кадр новее, чем after, но не дольше нескольких секунд. */
    private fun sendFrame(client: Socket, after: Long) {
        lastRequestAt = System.currentTimeMillis()
        var next: Frame? = null
        var number = 0L
        synchronized(lock) {
            val deadline = System.currentTimeMillis() + FRAME_WAIT_MS
            // "!=" вместо ">": после перезапуска камеры нумерация начинается заново.
            while (running && (frame == null || sequence == after)) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            if (sequence != after) next = frame
            number = sequence
        }
        val result = next
        if (result == null) {
            respond(client, "204 No Content")
        } else {
            respond(
                client, "200 OK", "image/jpeg", result.jpeg,
                "X-Seq: $number\r\nX-Rotation: ${result.rotationDegrees}\r\n",
            )
        }
    }

    private fun sendStatus(client: Socket) {
        val s = status
        val json = "{\"torchAvailable\":${s.torchAvailable},\"torchOn\":${s.torchOn}," +
            "\"canSwitch\":${s.canSwitch},\"zoom\":${s.zoomPercent}," +
            "\"maxZoom\":${s.maxZoomPercent},\"battery\":${s.batteryPercent}}"
        respond(client, "200 OK", "application/json", json.toByteArray())
    }

    private fun respond(
        client: Socket,
        code: String,
        type: String = "text/plain",
        body: ByteArray = ByteArray(0),
        extra: String = "",
    ) {
        val head = "HTTP/1.1 $code\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n$extra\r\n"
        val out = client.getOutputStream()
        out.write(head.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) line.append(c.toChar())
            if (line.length > MAX_LINE) throw IOException("Line too long")
        }
        return line.toString()
    }

    private fun parseForm(text: String): Map<String, String> =
        text.split("&").filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun close(socket: Socket) {
        try {
            socket.close()
        } catch (e: IOException) {
            // уже закрыт
        }
    }

    companion object {
        const val DEFAULT_PORT = 8080
        private const val MAX_CONNECTIONS = 16
        private const val MAX_HEADERS = 50
        private const val MAX_LINE = 4096
        private const val MAX_BODY = 256
        private const val MAX_TOKENS = 32
        private const val MAX_FAILURES = 5
        private const val LOCK_MS = 60_000L
        private const val FRAME_WAIT_MS = 3_000L
        private const val ACTIVE_MS = 5_000L
    }
}
