package com.phonetotv.phone

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var statusBadge: TextView
    private lateinit var ipDisplay: TextView
    private lateinit var fullUrlHint: TextView
    private lateinit var toggleServerBtn: AppCompatButton
    private lateinit var castScreenBtn: AppCompatButton
    private lateinit var mutePhoneCheck: CheckBox
    private lateinit var permissionBtn: AppCompatButton

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        launchMediaProjectionPrompt()
    }

    private val screenCastLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            if (!MediaServerService.isRunning) {
                ContextCompat.startForegroundService(this, Intent(this, MediaServerService::class.java))
                MediaServerService.isRunning = true
            }
            val castIntent = Intent(this, ScreenCastService::class.java).apply {
                putExtra(ScreenCastService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCastService.EXTRA_RESULT_DATA, result.data)
                putExtra(ScreenCastService.EXTRA_MUTE_PHONE, mutePhoneCheck.isChecked)
            }
            ContextCompat.startForegroundService(this, castIntent)
            ScreenCastHolder.isCasting = true
            refreshUi()
            Toast.makeText(
                this,
                "Casting live to Mi TV! Opening Google Photos...",
                Toast.LENGTH_LONG
            ).show()
            launchGooglePhotosApp()
        } else {
            Toast.makeText(this, "Screen cast cancelled.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusBadge = findViewById(R.id.statusBadge)
        ipDisplay = findViewById(R.id.ipDisplay)
        fullUrlHint = findViewById(R.id.fullUrlHint)
        toggleServerBtn = findViewById(R.id.toggleServerBtn)
        castScreenBtn = findViewById(R.id.castScreenBtn)
        mutePhoneCheck = findViewById(R.id.mutePhoneCheck)
        permissionBtn = findViewById(R.id.permissionBtn)

        toggleServerBtn.setOnClickListener {
            if (MediaServerService.isRunning) {
                stopService(Intent(this, MediaServerService::class.java))
                MediaServerService.isRunning = false
                if (ScreenCastHolder.isCasting) {
                    stopService(Intent(this, ScreenCastService::class.java))
                    ScreenCastHolder.clear()
                }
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

        castScreenBtn.setOnClickListener {
            if (ScreenCastHolder.isCasting) {
                stopService(Intent(this, ScreenCastService::class.java))
                ScreenCastHolder.clear()
                refreshUi()
                Toast.makeText(this, "Screen cast stopped.", Toast.LENGTH_SHORT).show()
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    launchMediaProjectionPrompt()
                }
            }
        }

        permissionBtn.setOnClickListener { requestStoragePermission() }
        requestNotificationPermissionIfNeeded()
        refreshUi()
    }

    private fun launchMediaProjectionPrompt() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCastLauncher.launch(mgr.createScreenCaptureIntent())
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun launchGooglePhotosApp() {
        try {
            val gPhotosIntent = packageManager.getLaunchIntentForPackage("com.google.android.apps.photos")
            if (gPhotosIntent != null) {
                gPhotosIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(gPhotosIntent)
            }
        } catch (_: Exception) {
        }
    }

    private fun refreshUi() {
        val ip = getLocalWifiIp()
        ipDisplay.text = ip
        fullUrlHint.text = "Browser URL: http://$ip:${LocalMediaServer.PORT}"

        if (MediaServerService.isRunning) {
            statusBadge.text = if (ScreenCastHolder.isCasting) {
                if (ScreenCastHolder.isAudioActive) "RUNNING  •  CASTING VIDEO + AUDIO"
                else "RUNNING  •  LIVE CASTING TO TV"
            } else {
                "RUNNING  •  HIGH-SPEED WI-FI"
            }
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

        if (ScreenCastHolder.isCasting) {
            castScreenBtn.text = "Stop Screen Cast"
            castScreenBtn.background = ContextCompat.getDrawable(this, R.drawable.btn_stop)
            castScreenBtn.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        } else {
            castScreenBtn.text = "Cast Screen to TV (Google Photos)"
            castScreenBtn.background = ContextCompat.getDrawable(this, R.drawable.btn_cast)
            castScreenBtn.setTextColor(ContextCompat.getColor(this, R.color.bg_deep))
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
