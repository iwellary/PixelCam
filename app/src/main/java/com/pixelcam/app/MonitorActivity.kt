package com.pixelcam.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.pixelcam.app.data.AppPrefs
import com.pixelcam.app.net.CameraBrowser
import com.pixelcam.app.net.DiscoveredCamera
import com.pixelcam.app.net.LanUtils
import com.pixelcam.app.net.Protocol

/** Поиск камер в сети и ввод адреса вручную. */
class MonitorActivity : Activity() {

    private lateinit var prefs: AppPrefs
    private lateinit var addressInput: EditText
    private lateinit var pinInput: EditText
    private lateinit var browser: CameraBrowser
    private lateinit var adapter: ArrayAdapter<DiscoveredCamera>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_monitor)
        prefs = AppPrefs(this)
        addressInput = findViewById(R.id.addressInput)
        pinInput = findViewById(R.id.pinInput)
        addressInput.setText(prefs.lastHost)
        pinInput.setText(prefs.lastPin)

        adapter = object : ArrayAdapter<DiscoveredCamera>(this, R.layout.item_camera, R.id.cameraName) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: layoutInflater.inflate(R.layout.item_camera, parent, false)
                getItem(position)?.let {
                    view.findViewById<TextView>(R.id.cameraName).text = it.name
                    view.findViewById<TextView>(R.id.cameraAddress).text = "${it.host}:${it.port}"
                }
                return view
            }
        }
        val list = findViewById<ListView>(R.id.cameraList)
        list.adapter = adapter
        list.emptyView = findViewById(R.id.emptyText)
        list.setOnItemClickListener { _, _, position, _ ->
            adapter.getItem(position)?.let {
                val address = "${it.host}:${it.port}"
                addressInput.setText(address)
                connect()
            }
        }
        browser = CameraBrowser(this) { cameras ->
            adapter.clear()
            adapter.addAll(cameras)
        }
        findViewById<View>(R.id.connectButton).setOnClickListener { connect() }
        findViewById<View>(R.id.refreshButton).setOnClickListener { browser.start() }
    }

    override fun onStart() {
        super.onStart()
        browser.start()
    }

    override fun onStop() {
        browser.stop()
        super.onStop()
    }

    private fun connect() {
        val text = addressInput.text.toString().trim()
        val target = LanUtils.parseHostPort(text, Protocol.DEFAULT_PORT)
        val pin = pinInput.text.toString().trim()
        when {
            target == null -> toast(R.string.bad_address)
            pin.length != PIN_LENGTH -> {
                toast(R.string.enter_pin)
                pinInput.requestFocus()
            }
            else -> {
                prefs.lastHost = text
                prefs.lastPin = pin
                startActivity(
                    Intent(this, ViewerActivity::class.java)
                        .putExtra(ViewerActivity.EXTRA_HOST, target.first.hostAddress)
                        .putExtra(ViewerActivity.EXTRA_PORT, target.second)
                        .putExtra(ViewerActivity.EXTRA_PIN, pin),
                )
            }
        }
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private companion object {
        const val PIN_LENGTH = 6
    }
}
