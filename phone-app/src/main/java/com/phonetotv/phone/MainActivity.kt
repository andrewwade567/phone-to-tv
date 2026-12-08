package com.phonetotv.phone

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var statusBadge: TextView
    private lateinit var ipDisplay: TextView
    private lateinit var fullUrlHint: TextView
    private lateinit var toggleServerBtn: Button
    private lateinit var permissionBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusBadge = findViewById(R.id.statusBadge)
        ipDisplay = findViewById(R.id.ipDisplay)
        fullUrlHint = findViewById(R.id.fullUrlHint)
        toggleServerBtn = findViewById(R.id.toggleServerBtn)
        permissionBtn = findViewById(R.id.permissionBtn)

        toggleServerBtn.setOnClickListener {
            if (MediaServerService.isRunning) {
                stopService(Intent(this, MediaServerService::class.java))
                MediaServerService.isRunning = false
            } else {
                if (!hasStoragePermission()) {
                    requestStoragePermission()
                    Toast.makeText(this, "Grant storage access first.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                ContextCompat.startForegroundService(this, Intent(this, MediaServerService::class.java))
                MediaServerService.isRunning = true
            }
            refreshUi()
        }

        permissionBtn.setOnClickListener { requestStoragePermission() }
        requestNotificationPermissionIfNeeded()
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun refreshUi() {
        val ip = getLocalWifiIp()
        ipDisplay.text = ip
        fullUrlHint.text = "Browser URL: http://$ip:${LocalMediaServer.PORT}"

        if (MediaServerService.isRunning) {
            statusBadge.text = "RUNNING  •  READY FOR MI TV"
            statusBadge.setTextColor(ContextCompat.getColor(this, R.color.green_on))
            toggleServerBtn.text = "Stop Server"
            toggleServerBtn.background = ContextCompat.getDrawable(this, R.drawable.btn_stop)
            toggleServerBtn.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        } else {
            statusBadge.text = "SERVER STOPPED"
            statusBadge.setTextColor(ContextCompat.getColor(this, R.color.red_off))
            toggleServerBtn.text = "Start Server"
            toggleServerBtn.background = ContextCompat.getDrawable(this, R.drawable.btn_start)
            toggleServerBtn.setTextColor(ContextCompat.getColor(this, R.color.bg_deep))
        }

        permissionBtn.text = if (hasStoragePermission()) "Storage Access Granted" else "Grant All Storage Access"
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                })
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 101)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 102)
        }
    }

    companion object {
        fun getLocalWifiIp(): String {
            return try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                var fallback = "127.0.0.1"
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (nif.name.startsWith("wlan") || ip.startsWith("192.168.")) return ip
                            fallback = ip
                        }
                    }
                }
                fallback
            } catch (_: Exception) {
                "127.0.0.1"
            }
        }
    }
}
