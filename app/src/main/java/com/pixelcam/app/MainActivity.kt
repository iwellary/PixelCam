package com.pixelcam.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import com.pixelcam.app.net.LanUtils

/** Стартовый экран: выбор роли телефона. */
class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.cameraButton).setOnClickListener {
            startActivity(Intent(this, CameraActivity::class.java))
        }
        findViewById<View>(R.id.monitorButton).setOnClickListener {
            startActivity(Intent(this, MonitorActivity::class.java))
        }
        findViewById<View>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        val address = LanUtils.lanAddresses().firstOrNull()?.address?.hostAddress
        findViewById<TextView>(R.id.networkStatus).text =
            if (address == null) getString(R.string.no_network) else getString(R.string.your_address, address)
    }
}
