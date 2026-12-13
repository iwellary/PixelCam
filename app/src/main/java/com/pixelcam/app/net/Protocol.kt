package com.pixelcam.app.net

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Двоичный протокол PixelCam поверх TCP.
 *
 * Рукопожатие:
 *   камера -> зритель: MAGIC, VERSION, nonce (16 байт)
 *   зритель -> камера: MAGIC, VERSION, HMAC-SHA256(PIN, nonce) (32 байта)
 *   камера -> зритель: код результата; при AUTH_OK ещё имя камеры
 *
 * Дальше идут сообщения вида «тип (1 байт) + тело».
 */
object Protocol {
    const val MAGIC = 0x50434D31 // "PCM1"
    const val VERSION = 1
    const val NONCE_SIZE = 16
    const val MAC_SIZE = 32
    const val DEFAULT_PORT = 8765
    const val MAX_FRAME_BYTES = 8 * 1024 * 1024

    const val AUTH_OK = 0
    const val AUTH_BAD_PIN = 1
    const val AUTH_LOCKED = 2
    const val AUTH_BUSY = 3

    // камера -> зритель
    const val MSG_FRAME = 1
    const val MSG_STATUS = 2
    const val MSG_PONG = 3

    // зритель -> камера
    const val CMD_PING = 10
    const val CMD_TORCH = 11
    const val CMD_SWITCH = 12
    const val CMD_ZOOM = 13

    fun authCode(pin: String, nonce: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pin.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(nonce)
    }

    fun writeFrame(out: DataOutputStream, frame: Frame) {
        out.writeByte(MSG_FRAME)
        out.writeShort(frame.rotationDegrees)
        out.writeInt(frame.jpeg.size)
        out.write(frame.jpeg)
    }

    /** Читает тело сообщения MSG_FRAME (байт типа уже прочитан). */
    fun readFrame(input: DataInputStream): Frame {
        val rotation = input.readShort().toInt()
        val size = input.readInt()
        if (size <= 0 || size > MAX_FRAME_BYTES) throw IOException("Bad frame size: $size")
        val data = ByteArray(size)
        input.readFully(data)
        return Frame(data, rotation)
    }

    fun writeStatus(out: DataOutputStream, status: CameraStatus) {
        out.writeByte(MSG_STATUS)
        out.writeBoolean(status.torchAvailable)
        out.writeBoolean(status.torchOn)
        out.writeBoolean(status.frontCamera)
        out.writeBoolean(status.canSwitch)
        out.writeInt(status.zoomPercent)
        out.writeInt(status.maxZoomPercent)
        out.writeInt(status.batteryPercent)
    }

    /** Читает тело сообщения MSG_STATUS (байт типа уже прочитан). */
    fun readStatus(input: DataInputStream): CameraStatus = CameraStatus(
        torchAvailable = input.readBoolean(),
        torchOn = input.readBoolean(),
        frontCamera = input.readBoolean(),
        canSwitch = input.readBoolean(),
        zoomPercent = input.readInt(),
        maxZoomPercent = input.readInt(),
        batteryPercent = input.readInt(),
    )

    fun writeCommand(out: DataOutputStream, command: Command) {
        when (command) {
            is Command.Torch -> {
                out.writeByte(CMD_TORCH)
                out.writeBoolean(command.on)
            }
            is Command.SwitchCamera -> out.writeByte(CMD_SWITCH)
            is Command.Zoom -> {
                out.writeByte(CMD_ZOOM)
                out.writeInt(command.percent)
            }
        }
    }
}

/** Один сжатый кадр. rotationDegrees: на сколько повернуть по часовой стрелке при показе. */
class Frame(val jpeg: ByteArray, val rotationDegrees: Int)

data class CameraStatus(
    val torchAvailable: Boolean = false,
    val torchOn: Boolean = false,
    val frontCamera: Boolean = false,
    val canSwitch: Boolean = false,
    val zoomPercent: Int = 100,
    val maxZoomPercent: Int = 100,
    val batteryPercent: Int = -1,
)

sealed class Command {
    data class Torch(val on: Boolean) : Command()
    object SwitchCamera : Command()
    data class Zoom(val percent: Int) : Command()
}
