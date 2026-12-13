package com.pixelcam.app

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.pixelcam.app.data.AppPrefs

class SettingsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        val prefs = AppPrefs(this)

        val name = findViewById<EditText>(R.id.nameInput)
        val pin = findViewById<EditText>(R.id.pinInput)
        val port = findViewById<EditText>(R.id.portInput)
        val resolution = findViewById<Spinner>(R.id.resolutionSpinner)
        val fps = findViewById<Spinner>(R.id.fpsSpinner)
        val quality = findViewById<SeekBar>(R.id.qualityBar)
        val qualityLabel = findViewById<TextView>(R.id.qualityLabel)
        val keepScreenOn = findViewById<CheckBox>(R.id.keepScreenOn)
        val front = findViewById<CheckBox>(R.id.startWithFront)

        resolution.adapter = spinnerAdapter(AppPrefs.RESOLUTIONS.map { "${it.first} × ${it.second}" })
        fps.adapter = spinnerAdapter(AppPrefs.FPS_VALUES.map { it.toString() })
        quality.max = AppPrefs.MAX_QUALITY - AppPrefs.MIN_QUALITY
        quality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                qualityLabel.text = getString(R.string.quality, AppPrefs.MIN_QUALITY + progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // При повороте экрана система сама восстановит введённые значения.
        name.setText(prefs.cameraName)
        pin.setText(prefs.pin)
        port.setText(prefs.port.toString())
        resolution.setSelection(prefs.resolutionIndex)
        fps.setSelection(AppPrefs.FPS_VALUES.indexOf(prefs.fps).coerceAtLeast(0))
        quality.progress = prefs.jpegQuality - AppPrefs.MIN_QUALITY
        qualityLabel.text = getString(R.string.quality, prefs.jpegQuality)
        keepScreenOn.isChecked = prefs.keepScreenOn
        front.isChecked = prefs.startWithFront

        findViewById<View>(R.id.newPinButton).setOnClickListener { pin.setText(prefs.newPin()) }
        findViewById<View>(R.id.saveButton).setOnClickListener {
            val newName = name.text.toString().trim()
            val newPin = pin.text.toString()
            val newPort = port.text.toString().toIntOrNull()
            when {
                newName.isEmpty() -> name.error = getString(R.string.error_name)
                newPin.length != 6 -> pin.error = getString(R.string.enter_pin)
                newPort == null || newPort !in 1024..65535 -> port.error = getString(R.string.error_port)
                else -> {
                    prefs.cameraName = newName
                    prefs.pin = newPin
                    prefs.port = newPort
                    prefs.resolutionIndex = resolution.selectedItemPosition
                    prefs.fps = AppPrefs.FPS_VALUES[fps.selectedItemPosition]
                    prefs.jpegQuality = AppPrefs.MIN_QUALITY + quality.progress
                    prefs.keepScreenOn = keepScreenOn.isChecked
                    prefs.startWithFront = front.isChecked
                    Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }
    }

    private fun spinnerAdapter(items: List<String>): ArrayAdapter<String> {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, items)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        return adapter
    }
}
