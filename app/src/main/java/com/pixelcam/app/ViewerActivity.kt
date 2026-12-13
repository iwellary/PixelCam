package com.pixelcam.app

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.pixelcam.app.data.SnapshotSaver
import com.pixelcam.app.net.CameraStatus
import com.pixelcam.app.net.Command
import com.pixelcam.app.net.Frame
import com.pixelcam.app.net.LanUtils
import com.pixelcam.app.net.Protocol
import com.pixelcam.app.net.StreamClient
import com.pixelcam.app.ui.FrameView
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Просмотр видео и управление камерой. При обрыве связи переподключается сам. */
class ViewerActivity : Activity() {

    private lateinit var frameView: FrameView
    private lateinit var statusText: TextView
    private lateinit var torchButton: Button
    private lateinit var switchButton: Button
    private lateinit var snapshotButton: Button
    private lateinit var zoomBar: SeekBar
    private val main = Handler(Looper.getMainLooper())

    private var client: StreamClient? = null
    private var lastFrame: Frame? = null
    private var status = CameraStatus()
    private var cameraName = ""
    private var zoomTracking = false

    private val reconnect = Runnable { connect() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        frameView = findViewById(R.id.frameView)
        statusText = findViewById(R.id.statusText)
        torchButton = findViewById(R.id.torchButton)
        switchButton = findViewById(R.id.switchButton)
        snapshotButton = findViewById(R.id.snapshotButton)
        zoomBar = findViewById(R.id.zoomBar)

        torchButton.setOnClickListener { client?.send(Command.Torch(!status.torchOn)) }
        switchButton.setOnClickListener { client?.send(Command.SwitchCamera) }
        snapshotButton.setOnClickListener { takeSnapshot() }
        zoomBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) client?.send(Command.Zoom(100 + progress))
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                zoomTracking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                zoomTracking = false
            }
        })
        setControlsEnabled(false)
    }

    override fun onStart() {
        super.onStart()
        connect()
    }

    override fun onStop() {
        main.removeCallbacks(reconnect)
        client?.stop()
        client = null
        super.onStop()
    }

    private fun connect() {
        val host = LanUtils.parseIpv4(intent.getStringExtra(EXTRA_HOST).orEmpty())
        if (host == null) {
            statusText.setText(R.string.bad_address)
            return
        }
        val port = intent.getIntExtra(EXTRA_PORT, Protocol.DEFAULT_PORT)
        val pin = intent.getStringExtra(EXTRA_PIN).orEmpty()
        statusText.setText(R.string.connecting)

        // Пока главный поток не взял предыдущий кадр, следующий не читаем.
        val drawSlot = Semaphore(1)
        lateinit var current: StreamClient
        current = StreamClient(host, port, pin, object : StreamClient.Listener {
            override fun onConnected(cameraName: String) {
                post(current) {
                    this@ViewerActivity.cameraName = cameraName
                    setControlsEnabled(true)
                    showStatus()
                }
            }

            override fun onFrame(frame: Frame) {
                val bitmap = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size) ?: return
                if (!drawSlot.tryAcquire(1, TimeUnit.SECONDS)) return
                main.post {
                    if (client === current) {
                        lastFrame = frame
                        frameView.show(bitmap, frame.rotationDegrees)
                    }
                    drawSlot.release()
                }
            }

            override fun onStatus(status: CameraStatus) {
                post(current) {
                    this@ViewerActivity.status = status
                    showStatus()
                }
            }

            override fun onDisconnected(error: StreamClient.Error) {
                post(current) { handleDisconnect(error) }
            }
        })
        client = current
        current.start()
    }

    /** Выполняет действие в главном потоке, если подключение всё ещё актуально. */
    private fun post(source: StreamClient, action: () -> Unit) {
        main.post { if (client === source) action() }
    }

    private fun handleDisconnect(error: StreamClient.Error) {
        setControlsEnabled(false)
        client = null
        val message = when (error) {
            StreamClient.Error.NOT_LOCAL -> R.string.error_not_local
            StreamClient.Error.NETWORK -> R.string.error_network
            StreamClient.Error.BAD_PIN -> R.string.error_bad_pin
            StreamClient.Error.LOCKED -> R.string.error_locked
            StreamClient.Error.BUSY -> R.string.error_busy
            StreamClient.Error.INCOMPATIBLE -> R.string.error_incompatible
        }
        statusText.setText(message)
        if (error == StreamClient.Error.NETWORK || error == StreamClient.Error.BUSY) {
            main.postDelayed(reconnect, RECONNECT_DELAY_MS)
        }
    }

    private fun showStatus() {
        val battery = if (status.batteryPercent in 0..100) "${status.batteryPercent}%" else "?"
        statusText.text = getString(R.string.viewer_status, cameraName, battery)
        torchButton.isEnabled = status.torchAvailable
        torchButton.setText(if (status.torchOn) R.string.torch_off else R.string.torch_on)
        switchButton.isEnabled = status.canSwitch
        zoomBar.max = (status.maxZoomPercent - 100).coerceAtLeast(0)
        zoomBar.isEnabled = status.maxZoomPercent > 100
        if (!zoomTracking) zoomBar.progress = status.zoomPercent - 100
    }

    private fun setControlsEnabled(enabled: Boolean) {
        torchButton.isEnabled = enabled && status.torchAvailable
        switchButton.isEnabled = enabled && status.canSwitch
        snapshotButton.isEnabled = enabled
        zoomBar.isEnabled = enabled && status.maxZoomPercent > 100
        frameView.alpha = if (enabled) 1f else 0.4f
    }

    private fun takeSnapshot() {
        val frame = lastFrame ?: return
        val needsPermission = Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        if (needsPermission) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_STORAGE)
            return
        }
        val context = applicationContext
        thread {
            val saved = SnapshotSaver.save(context, frame)
            main.post {
                val message = if (saved) R.string.snapshot_saved else R.string.snapshot_failed
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_STORAGE && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            takeSnapshot()
        }
    }

    companion object {
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_PIN = "pin"
        private const val REQUEST_STORAGE = 2
        private const val RECONNECT_DELAY_MS = 2_000L
    }
}
