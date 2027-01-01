package dev.utubo.notifypill

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.PorterDuff
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.widget.ImageViewCompat
import dev.utubo.notifypill.databinding.ActivityMainBinding

class MainActivity : ComponentActivity() {

    private companion object {
        const val RECEIVER_CLASS = "dev.utubo.notifypill.MacroCommandReceiver"
        const val EXTRA_PATTERN = "pattern"
        const val SAMPLE_PATTERN = "P:220,150,100,150,100,150"
    }

    private lateinit var binding: ActivityMainBinding

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        BleManager.connectOrScan(this, forceScan = false)
    }

    private val batteryPollHandler = Handler(Looper.getMainLooper())
    private val batteryPollIntervalMs = 60_000L

    private val batteryPollRunnable = object : Runnable {
        override fun run() {
            BleManager.requestBatteryRefresh(this@MainActivity)
            batteryPollHandler.postDelayed(this, batteryPollIntervalMs)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val initialMac = BleManager.getSavedMac(this) ?: getString(R.string.mac_unregistered)
        val initialBattery = BleManager.getBatteryPercent()?.let {
            getString(R.string.battery_percent, it)
        } ?: getString(R.string.battery_na)
        binding.statusText.text = getString(
            R.string.status_template,
            initialMac,
            initialBattery,
            getString(R.string.status_idle)
        )

        binding.btnScan.setOnClickListener {
            ensurePermissionsThen { BleManager.connectOrScan(this, forceScan = true) }
        }
        binding.btnSend1.setOnClickListener { sendLocalAction(MacroCommandReceiver.ACTION_NOTIFY) }
        binding.btnSend2.setOnClickListener { sendLocalAction(MacroCommandReceiver.ACTION_CALL) }
        binding.btnSendCustom.setOnClickListener { sendLocalCustom(SAMPLE_PATTERN) }
        binding.btnSendCustom.text = getString(R.string.btn_send_custom, SAMPLE_PATTERN)
        binding.btnBattery.setOnClickListener { BleManager.requestBatteryRefresh(this) }

        binding.btnCopyActionNotify.setOnClickListener {
            copyToClipboard("Action", MacroCommandReceiver.ACTION_NOTIFY)
        }
        binding.btnCopyActionCall.setOnClickListener {
            copyToClipboard("Action", MacroCommandReceiver.ACTION_CALL)
        }
        binding.btnCopyActionCustom.setOnClickListener {
            copyToClipboard("Action", MacroCommandReceiver.ACTION_CUSTOM)
        }
        binding.btnCopyPackage.setOnClickListener {
            copyToClipboard("Package", packageName)
        }
        binding.btnCopyPackage.text = packageName
        binding.btnCopyReceiver.setOnClickListener {
            copyToClipboard("Receiver", RECEIVER_CLASS)
        }
        binding.btnCopyReceiver.text = RECEIVER_CLASS
        binding.btnCopyExtraKey.setOnClickListener {
            copyToClipboard("ExtraKey", EXTRA_PATTERN)
        }
        binding.btnCopyPatternSample.setOnClickListener {
            copyToClipboard("Pattern", SAMPLE_PATTERN)
        }
        binding.btnCopyPatternSample.text = getString(R.string.btn_copy_extra_pattern_sample, SAMPLE_PATTERN)

        binding.btnBatterySettings.setOnClickListener {
            openBatteryOptimizationSettings()
        }

        ensurePermissionsThen {
            BleManager.connectOrScan(this, forceScan = false)
        }
    }

    private fun resolveConnectedColor(): Int {
        val typedValue = TypedValue()
        val resolved = theme.resolveAttribute(android.R.attr.textColorPrimary, typedValue, true)
        if (resolved) {
            if (typedValue.resourceId != 0) {
                return ContextCompat.getColor(this, typedValue.resourceId)
            }
            if (typedValue.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
                return typedValue.data
            }
        }
        return 0xFF1E293B.toInt()
    }

    private fun updateTopPillTint(
        connected: Boolean,
        batteryPercent: Int?,
        connecting: Boolean = BleManager.isConnecting()
    ) {
        val color = when {
            connected && batteryPercent != null && batteryPercent <= 15 ->
                ContextCompat.getColor(this, android.R.color.holo_orange_light)
            connected && batteryPercent != null && batteryPercent <= 30 ->
                ContextCompat.getColor(this, android.R.color.holo_blue_light)
            connected ->
                resolveConnectedColor()
            connecting ->
                ContextCompat.getColor(this, android.R.color.holo_blue_light)
            else ->
                ContextCompat.getColor(this, android.R.color.darker_gray)
        }

        ImageViewCompat.setImageTintMode(binding.ivTopPill, PorterDuff.Mode.SRC_IN)
        ImageViewCompat.setImageTintList(binding.ivTopPill, ColorStateList.valueOf(color))
    }

    private fun renderStatus(msg: String, battery: Int?) {
        val mac = BleManager.getSavedMac(this) ?: getString(R.string.mac_unregistered)
        val batLabel = battery?.let { getString(R.string.battery_percent, it) }
            ?: getString(R.string.battery_na)
        binding.statusText.text = getString(R.string.status_template, mac, batLabel, msg)

        updateTopPillTint(
            connected = BleManager.isConnected(),
            connecting = BleManager.isConnecting(),
            batteryPercent = battery
        )
    }

    override fun onResume() {
        super.onResume()
        BleManager.batteryOpsEnabled = true
        BleManager.setStatusListener { msg, battery ->
            runOnUiThread { renderStatus(msg, battery) }
        }
        batteryPollHandler.removeCallbacks(batteryPollRunnable)
        batteryPollHandler.postDelayed(batteryPollRunnable, 300L)
    }

    override fun onPause() {
        BleManager.batteryOpsEnabled = false
        batteryPollHandler.removeCallbacks(batteryPollRunnable)
        BleManager.setStatusListener(null)
        super.onPause()
    }

    private fun copyToClipboard(label: String, value: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        @Suppress("UsePropertyAccessSyntax")
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, getString(R.string.toast_copied, value), Toast.LENGTH_SHORT).show()
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationSettings() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val isIgnoring = pm.isIgnoringBatteryOptimizations(packageName)

        if (!isIgnoring) {
            val requestIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = "package:$packageName".toUri()
            }
            if (tryStartActivity(requestIntent)) return
        }

        val detailIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = "package:$packageName".toUri()
        }
        if (!tryStartActivity(detailIntent)) {
            Toast.makeText(
                this,
                getString(R.string.toast_battery_settings_unavailable),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun tryStartActivity(intent: Intent): Boolean =
        runCatching {
            startActivity(intent)
            true
        }.getOrDefault(false)

    private fun sendLocalAction(action: String) {
        val intent = Intent(this, MacroCommandReceiver::class.java).apply {
            this.action = action
        }
        sendBroadcast(intent)
    }

    @Suppress("SameParameterValue")
    private fun sendLocalCustom(pattern: String) {
        val intent = Intent(this, MacroCommandReceiver::class.java).apply {
            action = MacroCommandReceiver.ACTION_CUSTOM
            putExtra(EXTRA_PATTERN, pattern)
        }
        sendBroadcast(intent)
    }

    private fun ensurePermissionsThen(onGranted: () -> Unit) {
        if (BleManager.hasBlePermissions(this)) {
            onGranted()
            return
        }
        permLauncher.launch(
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        )
    }
}