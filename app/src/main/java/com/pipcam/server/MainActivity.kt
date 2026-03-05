package com.pipcam.server

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val PERMISSION_REQUEST_CODE = 100
    private val REQUIRED_PERMISSIONS = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    private lateinit var btnCamera: Button
    private lateinit var btnMic: Button
    private lateinit var btnSwitch: Button
    private lateinit var urlText: TextView

    private var isCameraEnabled = true
    private var isMicEnabled = true
    private var isUsingFrontCamera = false

    // Listen for state updates from service
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                CameraStreamService.ACTION_TOGGLE_CAMERA -> {
                    isCameraEnabled = !isCameraEnabled
                    updateButtons()
                }
                CameraStreamService.ACTION_TOGGLE_MIC -> {
                    isMicEnabled = !isMicEnabled
                    updateButtons()
                }
                CameraStreamService.ACTION_SWITCH_CAMERA -> {
                    isUsingFrontCamera = !isUsingFrontCamera
                    updateButtons()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnCamera = findViewById(R.id.btnCamera)
        btnMic = findViewById(R.id.btnMic)
        btnSwitch = findViewById(R.id.btnSwitch)
        urlText = findViewById(R.id.urlText)

        if (allPermissionsGranted()) {
            startStreamingService()
            updateUrl()
        } else {
            ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, PERMISSION_REQUEST_CODE)
        }

        btnCamera.setOnClickListener {
            sendBroadcast(Intent(CameraStreamService.ACTION_TOGGLE_CAMERA).setPackage(packageName))
        }

        btnMic.setOnClickListener {
            isMicEnabled = !isMicEnabled
            sendBroadcast(Intent(CameraStreamService.ACTION_TOGGLE_MIC).setPackage(packageName))

            updateButtons()
        }

        btnSwitch.setOnClickListener {
            isUsingFrontCamera = !isUsingFrontCamera
            sendBroadcast(Intent(CameraStreamService.ACTION_SWITCH_CAMERA).setPackage(packageName))

            updateButtons()
        }

        updateButtons()
    }

    override fun onResume() {
        super.onResume()
        ContextCompat.registerReceiver(
            this,
            stateReceiver,
            IntentFilter().apply {
                addAction(CameraStreamService.ACTION_TOGGLE_CAMERA)
                addAction(CameraStreamService.ACTION_TOGGLE_MIC)
                addAction(CameraStreamService.ACTION_SWITCH_CAMERA)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        updateUrl()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(stateReceiver) } catch (e: Exception) { }
    }

    private fun startStreamingService() {
        val serviceIntent = Intent(this, CameraStreamService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun updateButtons() {
        btnCamera.text = if (isCameraEnabled) "📷 Cam ON" else "📷 Cam OFF"
        btnMic.text = if (isMicEnabled) "🎤 Mic ON" else "🎤 Mic OFF"
        btnSwitch.text = if (isUsingFrontCamera) "🔄 Front" else "🔄 Back"

        btnCamera.alpha = if (isCameraEnabled) 1.0f else 0.5f
        btnMic.alpha = if (isMicEnabled) 1.0f else 0.5f
    }

    private fun updateUrl() {
        val ip = getWifiIpAddress()
        urlText.text = "▶ http://$ip:4747/video    🎤 http://$ip:4747/audio"
    }

    private fun getWifiIpAddress(): String {
        return try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ipInt = wifiManager.connectionInfo.ipAddress
            String.format(
                "%d.%d.%d.%d",
                ipInt and 0xff,
                ipInt shr 8 and 0xff,
                ipInt shr 16 and 0xff,
                ipInt shr 24 and 0xff
            )
        } catch (e: Exception) {
            "0.0.0.0"
        }
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE && allPermissionsGranted()) {
            startStreamingService()
            updateUrl()
        }
    }
}