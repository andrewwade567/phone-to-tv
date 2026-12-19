package com.phonetotv.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.View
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
    private lateinit var homeWifiHint: TextView
    private lateinit var toggleServerBtn: AppCompatButton
    private lateinit var castScreenBtn: AppCompatButton
    private lateinit var autoWifiCheck: CheckBox
    private lateinit var mutePhoneCheck: CheckBox
    private lateinit var hdQualityCheck: CheckBox
    private lateinit var liveCameraBtn: AppCompatButton
    private lateinit var remoteSwipeBtn: AppCompatButton
    private lateinit var batteryOptBtn: AppCompatButton
    private lateinit var permissionBtn: AppCompatButton

    private val serverPrefs by lazy {
        getSharedPreferences(MediaServerService.PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startActivity(Intent(this, LiveCameraActivity::class.java))
        } else {
            Toast.makeText(this, "Camera permission denied.", Toast.LENGTH_SHORT).show()
        }
    }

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
                putExtra(ScreenCastService.EXTRA_HD_QUALITY, hdQualityCheck.isChecked)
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
        homeWifiHint = findViewById(R.id.homeWifiHint)
        toggleServerBtn = findViewById(R.id.toggleServerBtn)
        castScreenBtn = findViewById(R.id.castScreenBtn)
        autoWifiCheck = findViewById(R.id.autoWifiCheck)
        mutePhoneCheck = findViewById(R.id.mutePhoneCheck)
        hdQualityCheck = findViewById(R.id.hdQualityCheck)
        liveCameraBtn = findViewById(R.id.liveCameraBtn)
        remoteSwipeBtn = findViewById(R.id.remoteSwipeBtn)
        batteryOptBtn = findViewById(R.id.batteryOptBtn)
        permissionBtn = findViewById(R.id.permissionBtn)

        autoWifiCheck.isChecked = serverPrefs.getBoolean(MediaServerService.KEY_AUTO_WIFI, false)

        autoWifiCheck.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (!hasStoragePermission()) {
                    autoWifiCheck.isChecked = false
                    requestStoragePermission()
                    Toast.makeText(this, "Grant storage access first.", Toast.LENGTH_SHORT).show()
                    return@setOnCheckedChangeListener
                }
                val ip = getLocalWifiIp()
                val prefix = if (ip != "127.0.0.1" && ip.contains(".")) {
                    ip.substringBeforeLast(".") + "."
                } else {
                    ""
                }
                serverPrefs.edit()
                    .putBoolean(MediaServerService.KEY_AUTO_WIFI, true)
                    .putString(MediaServerService.KEY_HOME_PREFIX, prefix)
                    .apply()

                ContextCompat.startForegroundService(this, Intent(this, MediaServerService::class.java))
                MediaServerService.isRunning = true

                if (!isIgnoringBatteryOptimizations()) {
                    requestIgnoreBatteryOptimizations()
                }
                Toast.makeText(
                    this,
                    "Auto-start ON for any Wi-Fi! (Auto-pauses on 5G)",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                serverPrefs.edit()
                    .putBoolean(MediaServerService.KEY_AUTO_WIFI, false)
                    .apply()
                if (MediaServerService.isRunning) {
                    ContextCompat.startForegroundService(this, Intent(this, MediaServerService::class.java))
                }
                Toast.makeText(this, "Wi-Fi Auto-Start turned OFF.", Toast.LENGTH_SHORT).show()
            }
            refreshUi()
        }

        toggleServerBtn.setOnClickListener {
            if (MediaServerService.isRunning) {
                stopService(Intent(this, MediaServerService::class.java))
                MediaServerService.isRunning = false
                MediaServerService.isServing = false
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

        liveCameraBtn.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                startActivity(Intent(this, LiveCameraActivity::class.java))
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        remoteSwipeBtn.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(
                    this,
                    "Turn ON 'Phone to TV Remote Swipe' in Downloaded Apps",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
            }
        }
        batteryOptBtn.setOnClickListener { requestIgnoreBatteryOptimizations() }
        permissionBtn.setOnClickListener { requestStoragePermission() }
        requestNotificationPermissionIfNeeded()

        // If Auto-Start is enabled and server isn't running yet, start it automatically
        if (autoWifiCheck.isChecked && hasStoragePermission() && !MediaServerService.isRunning) {
            ContextCompat.startForegroundService(this, Intent(this, MediaServerService::class.java))
            MediaServerService.isRunning = true
        }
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

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Exception) {
            true
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    private fun refreshUi() {
        val ip = getLocalWifiIp()
        ipDisplay.text = ip
        fullUrlHint.text = "Browser URL: http://$ip:${LocalMediaServer.PORT}  •  TV Auto-Connects"

        val autoOn = serverPrefs.getBoolean(MediaServerService.KEY_AUTO_WIFI, false)
        homeWifiHint.text = if (autoOn) {
            "Auto-runs on ANY Wi-Fi network (Auto-pauses on 5G)"
        } else {
            "Turn ON to auto-start on any Wi-Fi & switch seamlessly"
        }

        if (MediaServerService.isRunning) {
            if (ScreenCastHolder.isCasting) {
                statusBadge.text = if (ScreenCastHolder.isAudioActive) "RUNNING  •  CASTING VIDEO + AUDIO"
                else "RUNNING  •  LIVE CASTING TO TV"
                statusBadge.setTextColor(ContextCompat.getColor(this, R.color.green_on))
            } else if (autoOn && !MediaServerService.isServing) {
                statusBadge.text = "STANDBY  •  WAITING FOR HOME WI-FI"
                statusBadge.setTextColor(ContextCompat.getColor(this, R.color.accent))
            } else {
                statusBadge.text = if (autoOn) "RUNNING  •  HOME WI-FI AUTO-ON" else "RUNNING  •  HIGH-SPEED WI-FI"
                statusBadge.setTextColor(ContextCompat.getColor(this, R.color.green_on))
            }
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

        remoteSwipeBtn.text = if (RemoteControlAccessibilityService.isEnabled) {
            "TV Remote Swipe Control: ON"
        } else {
            "Enable TV Remote Swipe Control (Google Photos)"
        }
        batteryOptBtn.visibility = if (isIgnoringBatteryOptimizations()) View.GONE else View.VISIBLE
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
