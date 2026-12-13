package com.pixelcam.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import com.pixelcam.app.net.Frame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Обёртка над Camera2: превью на экране плюс поток кадров для сети.
 * Публичные методы можно вызывать из главного потока, вся работа идёт в потоке камеры.
 */
class CameraController(
    context: Context,
    private val jpegQuality: Int,
    private val fps: Int,
    private val listener: Listener,
) {
    interface Listener {
        /** false, если зрителей нет и кадры можно не сжимать. */
        fun wantsFrames(): Boolean

        /** Вызывается из потока камеры. */
        fun onFrame(frame: Frame)

        /** Камера открыта или изменились фонарик/зум. */
        fun onStateChanged()

        fun onError(configurationFailed: Boolean)
    }

    /** Поворот экрана в градусах (0, 90, 180, 270). */
    @Volatile var displayRotation = 0

    @Volatile var torchOn = false
        private set
    @Volatile var torchAvailable = false
        private set
    @Volatile var zoomPercent = 100
        private set
    @Volatile var maxZoomPercent = 100
        private set
    @Volatile var frontCamera = false
        private set

    private val manager = context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("pixelcam-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val converter = YuvConverter()

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var requestBuilder: CaptureRequest.Builder? = null
    private var sensorArray: Rect? = null
    private var sensorOrientation = 90
    private var generation = 0
    private var nextFrameAt = 0L

    fun hasCamera(front: Boolean): Boolean = findCameraId(front) != null

    /** Ближайший поддерживаемый камерой размер, не превышающий запрошенный. */
    fun chooseSize(front: Boolean, width: Int, height: Int): Size {
        val fallback = Size(640, 480)
        return try {
            val id = findCameraId(front) ?: findCameraId(!front) ?: return fallback
            val map = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return fallback
            val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
            sizes.firstOrNull { it.width == width && it.height == height }
                ?: sizes.filter { it.width <= width && it.height <= height }
                    .maxByOrNull { it.width * it.height }
                ?: sizes.minByOrNull { it.width * it.height }
                ?: fallback
        } catch (e: CameraAccessException) {
            fallback
        }
    }

    /** Разрешение CAMERA должно быть уже выдано, а surface иметь размер size. */
    @SuppressLint("MissingPermission")
    fun open(front: Boolean, preview: Surface, size: Size) {
        handler.post {
            closeInternal()
            val current = generation
            try {
                val id = findCameraId(front) ?: findCameraId(!front)
                if (id == null) {
                    listener.onError(false)
                    return@post
                }
                readCharacteristics(id)
                val imageReader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
                imageReader.setOnImageAvailableListener({ onImage(it) }, handler)
                reader = imageReader

                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (current != generation) {
                            camera.close()
                            return
                        }
                        device = camera
                        createSession(camera, preview, imageReader.surface, current)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (current == generation) {
                            closeInternal()
                            listener.onError(false)
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        if (current == generation) {
                            closeInternal()
                            listener.onError(false)
                        }
                    }
                }, handler)
            } catch (e: CameraAccessException) {
                listener.onError(false)
            } catch (e: SecurityException) {
                listener.onError(false)
            } catch (e: IllegalArgumentException) {
                listener.onError(false)
            }
        }
    }

    /** Синхронно закрывает камеру: после возврата surface можно уничтожать. */
    fun close() {
        if (!thread.isAlive) return
        val done = CountDownLatch(1)
        handler.post {
            closeInternal()
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
    }

    fun release() {
        close()
        thread.quitSafely()
    }

    fun setTorch(on: Boolean) {
        handler.post {
            torchOn = on && torchAvailable
            applyRequest()
            listener.onStateChanged()
        }
    }

    fun setZoom(percent: Int) {
        handler.post {
            zoomPercent = percent.coerceIn(100, maxZoomPercent)
            applyRequest()
            listener.onStateChanged()
        }
    }

    private fun findCameraId(front: Boolean): String? {
        val wanted = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        return try {
            manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted
            }
        } catch (e: CameraAccessException) {
            null
        }
    }

    private fun readCharacteristics(id: String) {
        val info = manager.getCameraCharacteristics(id)
        frontCamera = info.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        sensorOrientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        sensorArray = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        torchAvailable = info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val maxZoom = info.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        maxZoomPercent = (maxZoom * 100).toInt().coerceAtLeast(100)
        zoomPercent = 100
        torchOn = false
    }

    @Suppress("DEPRECATION")
    private fun createSession(camera: CameraDevice, preview: Surface, frames: Surface, current: Int) {
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            builder.addTarget(frames)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            chooseFpsRange(camera.id)?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            requestBuilder = builder

            camera.createCaptureSession(listOf(preview, frames), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (current != generation) return
                    this@CameraController.session = session
                    applyRequest()
                    listener.onStateChanged()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (current == generation) listener.onError(true)
                }
            }, handler)
        } catch (e: CameraAccessException) {
            listener.onError(false)
        } catch (e: IllegalStateException) {
            listener.onError(false)
        } catch (e: IllegalArgumentException) {
            listener.onError(true)
        }
    }

    private fun chooseFpsRange(id: String): Range<Int>? {
        val ranges = manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return ranges.filter { it.upper >= fps }
            .minWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
            ?: ranges.maxByOrNull { it.upper }
    }

    private fun applyRequest() {
        val builder = requestBuilder ?: return
        val active = session ?: return
        builder.set(
            CaptureRequest.FLASH_MODE,
            if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
        )
        sensorArray?.let { full ->
            val width = full.width() * 100 / zoomPercent
            val height = full.height() * 100 / zoomPercent
            val left = (full.width() - width) / 2
            val top = (full.height() - height) / 2
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + width, top + height))
        }
        try {
            active.setRepeatingRequest(builder.build(), null, handler)
        } catch (e: CameraAccessException) {
            listener.onError(false)
        } catch (e: IllegalStateException) {
            // сессия уже закрывается
        }
    }

    private fun onImage(source: ImageReader) {
        if (source !== reader) return
        val image = source.acquireLatestImage() ?: return
        image.use {
            val now = SystemClock.elapsedRealtime()
            if (now < nextFrameAt || !listener.wantsFrames()) return
            // Допуск в несколько миллисекунд не даёт терять каждый второй кадр.
            nextFrameAt = now + 1000L / fps - 5
            val jpeg = converter.toJpeg(it, jpegQuality)
            listener.onFrame(Frame(jpeg, frameRotation()))
        }
    }

    private fun frameRotation(): Int =
        if (frontCamera) {
            (sensorOrientation + displayRotation) % 360
        } else {
            (sensorOrientation - displayRotation + 360) % 360
        }

    private fun closeInternal() {
        generation++
        session?.close()
        session = null
        device?.close()
        device = null
        reader?.close()
        reader = null
        requestBuilder = null
        torchOn = false
    }
}
