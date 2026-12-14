package com.pixelcam.app.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class NetworkTest {

    private class ServerEvents : StreamServer.Listener {
        val counts = LinkedBlockingQueue<Int>()
        val commands = LinkedBlockingQueue<Command>()
        override fun onViewerCountChanged(count: Int) {
            counts.add(count)
        }
        override fun onCommand(command: Command) {
            commands.add(command)
        }
    }

    private class ClientEvents : StreamClient.Listener {
        val names = LinkedBlockingQueue<String>()
        val frames = LinkedBlockingQueue<Frame>()
        val statuses = LinkedBlockingQueue<CameraStatus>()
        val errors = LinkedBlockingQueue<StreamClient.Error>()
        override fun onConnected(cameraName: String) {
            names.add(cameraName)
        }
        override fun onFrame(frame: Frame) {
            frames.add(frame)
        }
        override fun onStatus(status: CameraStatus) {
            statuses.add(status)
        }
        override fun onDisconnected(error: StreamClient.Error) {
            errors.add(error)
        }
    }

    private val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private fun <T> LinkedBlockingQueue<T>.next(): T? = poll(5, TimeUnit.SECONDS)

    @Test
    fun streamsFramesStatusAndCommands() {
        val serverEvents = ServerEvents()
        val server = StreamServer(0, "123456", "Тест", serverEvents)
        val port = server.start()
        val clientEvents = ClientEvents()
        val client = StreamClient(loopback, port, "123456", clientEvents)
        try {
            server.publishStatus(CameraStatus(torchAvailable = true, maxZoomPercent = 400))
            client.start()
            assertEquals("Тест", clientEvents.names.next())
            assertEquals(1, serverEvents.counts.next())
            assertEquals(400, clientEvents.statuses.next()?.maxZoomPercent)

            val jpeg = ByteArray(200_000) { (it % 251).toByte() }
            server.publishFrame(Frame(jpeg, 90))
            val frame = clientEvents.frames.next()
            assertNotNull(frame)
            assertEquals(90, frame!!.rotationDegrees)
            assertArrayEquals(jpeg, frame.jpeg)

            client.send(Command.Torch(true))
            client.send(Command.Zoom(250))
            client.send(Command.SwitchCamera)
            assertEquals(Command.Torch(true), serverEvents.commands.next())
            assertEquals(Command.Zoom(250), serverEvents.commands.next())
            assertEquals(Command.SwitchCamera, serverEvents.commands.next())

            server.stop()
            assertEquals(StreamClient.Error.NETWORK, clientEvents.errors.next())
        } finally {
            client.stop()
            server.stop()
        }
    }

    @Test
    fun rejectsWrongPinAndLocksAfterFiveAttempts() {
        val server = StreamServer(0, "123456", "Тест", ServerEvents())
        val port = server.start()
        try {
            fun attempt(pin: String): StreamClient.Error? {
                val events = ClientEvents()
                StreamClient(loopback, port, pin, events).start()
                return events.errors.next()
            }
            repeat(5) { assertEquals(StreamClient.Error.BAD_PIN, attempt("000000")) }
            assertEquals(StreamClient.Error.LOCKED, attempt("123456"))
            assertEquals(0, server.viewerCount)
        } finally {
            server.stop()
        }
    }

    @Test
    fun servesBrowserViewerOnlyAfterPin() {
        val commands = LinkedBlockingQueue<Command>()
        val web = WebServer(0, "123456", "<html></html>", { commands.add(it) })
        val base = "http://127.0.0.1:${web.start()}"
        fun open(path: String, method: String = "GET", cookie: String? = null, body: String? = null) =
            (java.net.URL(base + path).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = method
                cookie?.let { setRequestProperty("Cookie", it) }
                body?.let {
                    doOutput = true
                    outputStream.use { out -> out.write(it.toByteArray()) }
                }
            }
        try {
            assertEquals(200, open("/").responseCode)
            assertEquals(401, open("/frame").responseCode)
            assertEquals(401, open("/login", "POST", body = "pin=000000").responseCode)
            val login = open("/login", "POST", body = "pin=123456")
            assertEquals(204, login.responseCode)
            val cookie = login.getHeaderField("Set-Cookie").substringBefore(';')

            web.publishFrame(Frame(byteArrayOf(1, 2, 3), 90))
            val frame = open("/frame?after=0", cookie = cookie)
            assertEquals("90", frame.getHeaderField("X-Rotation"))
            assertArrayEquals(byteArrayOf(1, 2, 3), frame.inputStream.readBytes())
            assertTrue(web.active)

            assertEquals(204, open("/command?torch=1", "POST", cookie, "").responseCode)
            assertEquals(Command.Torch(true), commands.next())
        } finally {
            web.stop()
        }
    }

    @Test
    fun refusesPeerOutsideLan() {
        val events = ClientEvents()
        StreamClient(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)), 80, "1", events).start()
        assertEquals(StreamClient.Error.NOT_LOCAL, events.errors.next())
    }

    @Test
    fun checksSubnetAndParsesAddresses() {
        val a = byteArrayOf(192.toByte(), 168.toByte(), 1, 10)
        val b = byteArrayOf(192.toByte(), 168.toByte(), 1, 200.toByte())
        val c = byteArrayOf(192.toByte(), 168.toByte(), 2, 10)
        assertTrue(LanUtils.sameSubnet(a, b, 24))
        assertFalse(LanUtils.sameSubnet(a, c, 24))
        assertTrue(LanUtils.sameSubnet(a, c, 22))
        assertFalse(LanUtils.sameSubnet(a, b, 0))
        assertEquals(9000, LanUtils.parseHostPort("192.168.1.5:9000", 8765)?.second)
        assertEquals(8765, LanUtils.parseHostPort(" 192.168.1.5 ", 8765)?.second)
        assertNull(LanUtils.parseHostPort("example.com", 8765))
        assertNull(LanUtils.parseHostPort("192.168.1.300", 8765))
        assertNull(LanUtils.parseHostPort("192.168.1.5:abc", 8765))
        assertFalse(LanUtils.isLanInterfaceName("rmnet_data0"))
        assertTrue(LanUtils.isLanInterfaceName("wlan0"))
    }
}
