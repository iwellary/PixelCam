package com.pixelcam.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.pixelcam.app.camera.CameraController
import com.pixelcam.app.data.AppPrefs
import com.pixelcam.app.net.CameraAdvertiser
import com.pixelcam.app.net.CameraStatus
import com.pixelcam.app.net.Command
import com.pixelcam.app.net.Frame
import com.pixelcam.app.net.LanUtils
import com.pixelcam.app.net.StreamServer
import com.pixelcam.app.net.WebServer
import com.pixelcam.app.ui.AutoFitSurfaceView
import java.io.IOException

/**
 * Режим камеры. Трансляция идёт, пока этот экран открыт:
 * Android не даёт приложению снимать из фона без foreground-службы.
 */
class CameraActivity : Activity(), SurfaceHolder.Callback, CameraController.Listener, StreamServer.Listener {

    private lateinit var prefs: AppPrefs
    private lateinit var preview: AutoFitSurfaceView
    private lateinit var infoText: TextView
    private lateinit var viewersText: TextView
    private lateinit var permissionButton: Button
    private lateinit var dimOverlay: View
    private lateinit var advertiser: CameraAdvertiser
    private val main = Handler(Looper.getMainLooper())

    private var camera: CameraController? = null
    @Volatile private var server: StreamServer? = null
    @Volatile private var web: WebServer? = null
    private var webPort = 0
    private var surfaceSize: Size? = null
    private var targetSize: Size? = null
    private var front = false
    private var useFallbackSize = false
    private var permissionAsked = false
    private var serverPort = 0
    private var cameraFailed = false

    private val statusTicker = object : Runnable {
        override fun run() {
            publishStatus()
            updateInfo()
            main.postDelayed(this, STATUS_INTERVAL_MS)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) = updateDisplayRotation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera)
        prefs = AppPrefs(this)
        front = savedInstanceState?.getBoolean(KEY_FRONT) ?: prefs.startWithFront
        advertiser = CameraAdvertiser(this)
        preview = findViewById(R.id.preview)
        infoText = findViewById(R.id.infoText)
        viewersText = findViewById(R.id.viewersText)
        permissionButton = findViewById(R.id.permissionButton)
        dimOverlay = findViewById(R.id.dimOverlay)

        preview.holder.addCallback(this)
        permissionButton.setOnClickListener { requestCameraPermission() }
        findViewById<View>(R.id.switchButton).setOnClickListener { switchCamera() }
        findViewById<View>(R.id.dimButton).setOnClickListener { setDimmed(true) }
        dimOverlay.setOnClickListener { setDimmed(false) }
        if (prefs.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_FRONT, front)
    }

    override fun onStart() {
        super.onStart()
        camera = CameraController(this, prefs.jpegQuality, prefs.fps, this)
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, main)
        updateDisplayRotation()
        startServer()
        main.post(statusTicker)

        if (hasCameraPermission()) {
            permissionButton.visibility = View.GONE
            prepareCamera()
        } else {
            permissionButton.visibility = View.VISIBLE
            if (!permissionAsked) requestCameraPermission()
        }
    }

    override fun onStop() {
        main.removeCallbacksAndMessages(null)
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
        advertiser.stop()
        server?.stop()
        server = null
        web?.stop()
        web = null
        camera?.release()
        camera = null
        super.onStop()
    }

    private fun startServer() {
        val name = prefs.cameraName
        val newServer = StreamServer(prefs.port, prefs.pin, name, this)
        try {
            serverPort = newServer.start()
            server = newServer
            advertiser.start(name, serverPort)
        } catch (e: IOException) {
            serverPort = 0
        }
        startWebServer()
        updateViewers(0)
        updateInfo()
    }

    private fun startWebServer() {
        val page = assets.open("viewer.html").bufferedReader().use { it.readText() }
        val newServer = WebServer(WebServer.DEFAULT_PORT, prefs.pin, page, ::onCommand)
        try {
            webPort = newServer.start()
            web = newServer
        } catch (e: IOException) {
            webPort = 0
        }
    }

    private fun updateInfo() {
        val addresses = LanUtils.lanAddresses()
        infoText.text = when {
            cameraFailed -> getString(R.string.camera_failed)
            serverPort == 0 -> getString(R.string.server_failed)
            addresses.isEmpty() -> getString(R.string.no_network)
            else -> getString(
                R.string.camera_info,
                addresses.joinToString("\n") { "${it.address.hostAddress}:$serverPort" },
                prefs.pin,
            )
        }
        if (webPort != 0 && !cameraFailed && addresses.isNotEmpty()) {
            val url = "http://${addresses.first().address.hostAddress}:$webPort"
            infoText.append("\n" + getString(R.string.browser_address, url))
        }
    }

    private fun updateViewers(count: Int) {
        viewersText.text = getString(R.string.viewers, count)
    }

    private fun setDimmed(dimmed: Boolean) {
        dimOverlay.visibility = if (dimmed) View.VISIBLE else View.GONE
        val attributes = window.attributes
        attributes.screenBrightness =
            if (dimmed) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = attributes
    }

    // --- Камера ---

    private fun prepareCamera() {
        val controller = camera ?: return
        if (!hasCameraPermission()) return
        cameraFailed = false
        updateInfo()
        val (width, height) =
            if (useFallbackSize) AppPrefs.RESOLUTIONS.first() else AppPrefs.RESOLUTIONS[prefs.resolutionIndex]
        val size = controller.chooseSize(front, width, height)
        targetSize = size
        preview.setAspectRatio(size.width, size.height)
        preview.holder.setFixedSize(size.width, size.height)
        openIfSurfaceReady()
    }

    private fun openIfSurfaceReady() {
        val size = targetSize ?: return
        if (surfaceSize != size || !hasCameraPermission()) return
        camera?.open(front, preview.holder.surface, size)
    }

    private fun switchCamera() {
        val controller = camera ?: return
        if (!controller.hasCamera(!front)) return
        controller.close()
        front = !front
        useFallbackSize = false
        prepareCamera()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceSize = Size(width, height)
        openIfSurfaceReady()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceSize = null
        camera?.close()
    }

    @Suppress("DEPRECATION")
    private fun updateDisplayRotation() {
        camera?.displayRotation = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    override fun wantsFrames(): Boolean = (server?.viewerCount ?: 0) > 0 || web?.active == true

    override fun onFrame(frame: Frame) {
        server?.publishFrame(frame)
        web?.publishFrame(frame)
    }

    override fun onStateChanged() {
        main.post { publishStatus() }
    }

    override fun onError(configurationFailed: Boolean) {
        main.post {
            if (camera == null) return@post
            if (configurationFailed && !useFallbackSize) {
                useFallbackSize = true
                prepareCamera()
            } else {
                cameraFailed = true
                updateInfo()
            }
        }
    }

    private fun publishStatus() {
        val controller = camera ?: return
        val battery = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val status =
            CameraStatus(
                torchAvailable = controller.torchAvailable,
                torchOn = controller.torchOn,
                frontCamera = controller.frontCamera,
                canSwitch = controller.hasCamera(true) && controller.hasCamera(false),
                zoomPercent = controller.zoomPercent,
                maxZoomPercent = controller.maxZoomPercent,
                batteryPercent = battery,
            )
        server?.publishStatus(status)
        web?.publishStatus(status)
    }

    // --- Сеть ---

    override fun onViewerCountChanged(count: Int) {
        main.post {
            if (server != null) {
                updateViewers(count)
                publishStatus()
            }
        }
    }

    override fun onCommand(command: Command) {
        main.post {
            when (command) {
                is Command.Torch -> camera?.setTorch(command.on)
                is Command.Zoom -> camera?.setZoom(command.percent)
                is Command.SwitchCamera -> switchCamera()
            }
        }
    }

    // --- Разрешения ---

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestCameraPermission() {
        // После «больше не спрашивать» системный диалог не появится: открываем настройки.
        if (permissionAsked && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null),
                ),
            )
            return
        }
        permissionAsked = true
        requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA && hasCameraPermission()) {
            permissionButton.visibility = View.GONE
            prepareCamera()
        }
    }

    private companion object {
        const val REQUEST_CAMERA = 1
        const val STATUS_INTERVAL_MS = 5_000L
        const val KEY_FRONT = "front"
    }
}
