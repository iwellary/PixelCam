package com.pixelcam.app.data

import android.content.Context
import android.os.Build
import com.pixelcam.app.net.Protocol
import java.security.SecureRandom

/** Все настройки приложения. Хранятся только на устройстве. */
class AppPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("pixelcam", Context.MODE_PRIVATE)

    var cameraName: String
        get() = prefs.getString("name", null) ?: "PixelCam ${Build.MODEL}".take(MAX_NAME_LENGTH)
        set(value) = prefs.edit().putString("name", value.take(MAX_NAME_LENGTH)).apply()

    var port: Int
        get() = prefs.getInt("port", Protocol.DEFAULT_PORT)
        set(value) = prefs.edit().putInt("port", value).apply()

    /** PIN камеры. Создаётся случайно при первом обращении. */
    var pin: String
        get() = prefs.getString("pin", null) ?: newPin().also { pin = it }
        set(value) = prefs.edit().putString("pin", value).apply()

    var resolutionIndex: Int
        get() = prefs.getInt("resolution", 1).coerceIn(0, RESOLUTIONS.lastIndex)
        set(value) = prefs.edit().putInt("resolution", value).apply()

    var fps: Int
        get() = prefs.getInt("fps", 15)
        set(value) = prefs.edit().putInt("fps", value).apply()

    var jpegQuality: Int
        get() = prefs.getInt("quality", 70)
        set(value) = prefs.edit().putInt("quality", value).apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keepScreenOn", true)
        set(value) = prefs.edit().putBoolean("keepScreenOn", value).apply()

    var startWithFront: Boolean
        get() = prefs.getBoolean("front", false)
        set(value) = prefs.edit().putBoolean("front", value).apply()

    // Последнее подключение зрителя.
    var lastHost: String
        get() = prefs.getString("lastHost", "") ?: ""
        set(value) = prefs.edit().putString("lastHost", value).apply()

    var lastPin: String
        get() = prefs.getString("lastPin", "") ?: ""
        set(value) = prefs.edit().putString("lastPin", value).apply()

    fun newPin(): String = (SecureRandom().nextInt(900_000) + 100_000).toString()

    companion object {
        const val MAX_NAME_LENGTH = 40
        val RESOLUTIONS = listOf(640 to 480, 1280 to 720, 1920 to 1080)
        val FPS_VALUES = listOf(10, 15, 24, 30)
        const val MIN_QUALITY = 30
        const val MAX_QUALITY = 95
    }
}
