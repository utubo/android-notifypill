package dev.utubo.notifypill

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import java.util.ArrayDeque
import java.util.UUID

object BleManager {
    private const val TAG = "NotifyPillBle"
    private const val PREFS_NAME = "notifypill_prefs"
    private const val KEY_MAC = "saved_mac"
    private const val TARGET_NAME = "NotifyPill"

    private val SERVICE_UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")
    private val WRITE_UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8")
    private val NOTIFY_UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a9")
    private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val BATTERY_SERVICE_UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    private val BATTERY_LEVEL_UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

    private const val MAX_RETRY_COUNT = 5
    private const val MAX_QUEUE_SIZE = 32
    private const val WRITE_STALL_TIMEOUT_MS = 2_500L
    private const val BATTERY_TIMEOUT_MS = 4_000L
    private const val MAX_CONSECUTIVE_WRITE_FAILURES = 2
    private const val MAX_BATTERY_TIMEOUTS = 2

    private const val MAX_BLE_PAYLOAD_BYTES = 20
    private const val MAX_BINARY_STEPS = 18 // 1(tag) + 1(duty) + 18 = 20 bytes
    private const val TAG_CUSTOM_PATTERN: Byte = 0x10

    @Volatile
    var batteryOpsEnabled: Boolean = false

    private data class QueuedCommand(
        val rawCmd: String,
        val payload: ByteArray,
        val hex: String,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as QueuedCommand

            if (rawCmd != other.rawCmd) return false
            if (!payload.contentEquals(other.payload)) return false
            if (hex != other.hex) return false

            return true
        }

        override fun hashCode(): Int {
            var result = rawCmd.hashCode()
            result = 31 * result + payload.contentHashCode()
            result = 31 * result + hex.hashCode()
            return result
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val commandQueue = ArrayDeque<QueuedCommand>()
    private val cccdQueue = ArrayDeque<BluetoothGattDescriptor>()

    private var bluetoothGatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var isConnected = false
    private var isConnecting = false
    private var isScanning = false
    private var isRecovering = false
    private var retryCount = 0
    private var batteryPercent: Int? = null
    private var statusMessage = "Idle"
    private var statusListener: ((status: String, batteryPercent: Int?) -> Unit)? = null

    private var pendingWrite: QueuedCommand? = null
    private var pendingWriteType: Int = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
    private var consecutiveWriteFailures = 0
    private var awaitingBatteryRead = false
    private var batteryTimeouts = 0
    private var pendingCccdDescriptor: BluetoothGattDescriptor? = null

    private var appContextRef: Context? = null

    private val retryRunnable = Runnable {
        val ctx = appContextRef ?: return@Runnable
        connectOrScan(ctx, forceScan = false)
    }

    private val writeStallRunnable = Runnable {
        val stalled = pendingWrite ?: return@Runnable
        Log.w(
            TAG,
            "Write stall detected for cmd=${stalled.rawCmd} len=${stalled.payload.size} hex=${stalled.hex} (type=$pendingWriteType)"
        )
        pendingWrite = null

        if (pendingWriteType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE &&
            commandQueue.peekFirst() === stalled
        ) {
            commandQueue.removeFirst()
            consecutiveWriteFailures = 0
            reportStatus("Sent (no-resp timeout): ${stalled.rawCmd} [${stalled.hex}]")
            flushQueueIfReady()
            return@Runnable
        }

        consecutiveWriteFailures += 1
        if (consecutiveWriteFailures >= MAX_CONSECUTIVE_WRITE_FAILURES) {
            forceReconnect("Write timeout (${stalled.rawCmd})")
        } else {
            flushQueueIfReady()
        }
    }

    private val batteryTimeoutRunnable = Runnable {
        if (!awaitingBatteryRead) return@Runnable
        awaitingBatteryRead = false
        batteryTimeouts += 1
        Log.w(TAG, "Battery read timeout #$batteryTimeouts")
        if (batteryTimeouts >= MAX_BATTERY_TIMEOUTS) {
            forceReconnect("Zombie connection (battery read timeout)")
        } else {
            flushQueueIfReady()
        }
    }

    fun isConnected(): Boolean = isConnected
    fun isConnecting(): Boolean = isConnecting

    fun isValidCommand(cmd: String): Boolean {
        if (cmd == "1" || cmd == "2" || cmd == "B") return true
        if (!cmd.startsWith("P:")) return false
        val parts = cmd.removePrefix("P:").split(",")
        if (parts.size < 2 || parts.size % 2 != 0) return false
        val duty = parts[0].toIntOrNull() ?: return false
        return duty in 0..255 && parts.drop(1).all { token ->
            val ms = token.toIntOrNull() ?: return@all false
            ms in 0..5000
        }
    }

    fun setStatusListener(listener: ((status: String, batteryPercent: Int?) -> Unit)?) {
        statusListener = listener
        listener?.invoke(statusMessage, batteryPercent)
    }

    fun getSavedMac(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_MAC, null)

    fun getBatteryPercent(): Int? = batteryPercent

    private fun saveMac(context: Context, mac: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putString(KEY_MAC, mac) }
    }

    fun hasBlePermissions(context: Context): Boolean {
        val scanOk = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        val connOk = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        return scanOk && connOk
    }

    private fun reportStatus(msg: String) {
        statusMessage = msg
        Log.d(TAG, msg)
        mainHandler.post { statusListener?.invoke(statusMessage, batteryPercent) }
    }

    private fun clearTransientTimersAndFlags() {
        mainHandler.removeCallbacks(writeStallRunnable)
        mainHandler.removeCallbacks(batteryTimeoutRunnable)
        pendingWrite = null
        awaitingBatteryRead = false
        pendingCccdDescriptor = null
        cccdQueue.clear()
    }

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format("%02X", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun encodePayload(cmd: String): ByteArray? {
        if (cmd == "1" || cmd == "2" || cmd == "B") {
            return cmd.toByteArray(Charsets.UTF_8)
        }

        if (cmd.startsWith("P:")) {
            val parts = cmd.removePrefix("P:").split(",")
            if (parts.size < 2 || parts.size % 2 != 0) return null
            val duty = parts[0].toIntOrNull()?.coerceIn(0, 255) ?: return null
            val durations = parts.drop(1).map { it.toIntOrNull() ?: return null }
            val stepCount = minOf(durations.size, MAX_BINARY_STEPS)
            val out = ByteArray(2 + stepCount)
            out[0] = TAG_CUSTOM_PATTERN
            out[1] = duty.toByte()
            for (i in 0 until stepCount) {
                val ms = durations[i].coerceIn(0, 5000)
                val units = if (ms == 0) 0 else ((ms + 5) / 10).coerceIn(1, 255)
                out[2 + i] = units.toByte()
            }
            return out
        }

        val bytes = cmd.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= MAX_BLE_PAYLOAD_BYTES) bytes else null
    }

    fun enqueueCommand(context: Context, cmd: String) {
        if (!isValidCommand(cmd)) {
            reportStatus("Invalid command: $cmd")
            return
        }
        val payload = encodePayload(cmd) ?: run {
            reportStatus("Encode failed: $cmd")
            return
        }
        val hex = toHex(payload)
        val item = QueuedCommand(rawCmd = cmd, payload = payload, hex = hex)

        val appContext = context.applicationContext
        appContextRef = appContext

        mainHandler.post {
            if (commandQueue.size >= MAX_QUEUE_SIZE) {
                commandQueue.removeFirst()
            }
            commandQueue.addLast(item)
            Log.d(TAG, "Queued cmd=$cmd len=${payload.size} hex=$hex")

            if (isConnected && bluetoothGatt != null && writeChar != null) {
                flushQueueIfReady()
            } else if (!isConnecting && !isScanning) {
                connectOrScan(appContext, forceScan = false)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connectOrScan(context: Context, forceScan: Boolean = false) {
        val appContext = context.applicationContext
        appContextRef = appContext
        mainHandler.removeCallbacks(retryRunnable)

        if (!hasBlePermissions(appContext)) {
            reportStatus("Missing BLE permissions")
            return
        }

        val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = btManager.adapter ?: run {
            reportStatus("Bluetooth not available")
            return
        }
        if (!adapter.isEnabled) {
            reportStatus("Bluetooth is OFF")
            return
        }

        val savedMac = getSavedMac(appContext)
        if (!forceScan && savedMac != null) {
            connectToAddress(appContext, adapter, savedMac)
        } else {
            startScan(appContext, adapter)
        }
    }

    @SuppressLint("MissingPermission")
    private fun flushQueueIfReady() {
        if (pendingWrite != null || awaitingBatteryRead || pendingCccdDescriptor != null) return
        val gatt = bluetoothGatt ?: return
        if (!isConnected) return

        if (cccdQueue.isNotEmpty()) {
            val nextDesc = cccdQueue.removeFirst()
            startCccdWriteIfNeeded(gatt, nextDesc)
            return
        }

        val char = writeChar ?: return
        if (commandQueue.isEmpty()) return

        val nextCmd = commandQueue.peekFirst() ?: return
        val writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        if (writePayloadInternal(gatt, char, nextCmd, writeType)) {
            pendingWrite = nextCmd
            pendingWriteType = writeType
            mainHandler.removeCallbacks(writeStallRunnable)
            mainHandler.postDelayed(writeStallRunnable, WRITE_STALL_TIMEOUT_MS)
        } else {
            consecutiveWriteFailures += 1
            if (consecutiveWriteFailures >= MAX_CONSECUTIVE_WRITE_FAILURES) {
                forceReconnect("Consecutive write failures")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToAddress(context: Context, adapter: BluetoothAdapter, address: String) {
        clearTransientTimersAndFlags()
        isConnecting = true
        isConnected = false
        writeChar = null
        reportStatus("Connecting to $address")

        val device = adapter.getRemoteDevice(address)
        bluetoothGatt?.close()
        bluetoothGatt = null

        @Suppress("DEPRECATION")
        bluetoothGatt = device.connectGatt(
            context,
            false,
            gattCallback,
            BluetoothDevice.TRANSPORT_LE
        )
    }

    @SuppressLint("MissingPermission")
    private fun startScan(context: Context, adapter: BluetoothAdapter) {
        val scanner = adapter.bluetoothLeScanner ?: run {
            reportStatus("BLE scanner unavailable")
            return
        }
        if (isScanning) return

        isScanning = true
        isConnecting = false
        reportStatus("Scanning for $TARGET_NAME...")

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.device.name ?: result.scanRecord?.deviceName
                if (name == TARGET_NAME) {
                    stopScanSafely(adapter, this)
                    val addr = result.device.address
                    saveMac(context, addr)
                    retryCount = 0
                    reportStatus("Found & saved: $addr")
                    connectToAddress(context, adapter, addr)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                isScanning = false
                reportStatus("Scan failed: $errorCode")
                scheduleRetry()
            }
        }

        scanner.startScan(callback)
        mainHandler.postDelayed({
            if (isScanning) {
                stopScanSafely(adapter, callback)
                reportStatus("Device not found during scan")
                scheduleRetry()
            }
        }, 8000)
    }

    @SuppressLint("MissingPermission")
    private fun stopScanSafely(adapter: BluetoothAdapter, callback: ScanCallback) {
        if (!isScanning) return
        isScanning = false
        runCatching { adapter.bluetoothLeScanner?.stopScan(callback) }
    }

    private fun scheduleRetry() {
        if (commandQueue.isEmpty() && retryCount >= MAX_RETRY_COUNT) {
            reportStatus("Retry limit reached")
            return
        }
        retryCount = (retryCount + 1).coerceAtMost(MAX_RETRY_COUNT)
        val delayMs = (1000L * (1 shl (retryCount - 1))).coerceAtMost(30_000L)
        reportStatus("Scheduling retry #$retryCount in ${delayMs / 1000}s")
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.postDelayed(retryRunnable, delayMs)
    }

    @SuppressLint("MissingPermission")
    private fun forceReconnect(reason: String, resetRetry: Boolean = false) {
        if (isRecovering) return
        isRecovering = true

        clearTransientTimersAndFlags()
        mainHandler.removeCallbacks(retryRunnable)
        consecutiveWriteFailures = 0
        batteryTimeouts = 0

        isConnected = false
        isConnecting = false
        writeChar = null

        val gatt = bluetoothGatt
        bluetoothGatt = null
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }

        if (resetRetry) retryCount = 0
        reportStatus("Reconnecting: $reason")
        isRecovering = false

        if (appContextRef != null) {
            scheduleRetry()
        }
    }

    @Suppress("SameParameterValue")
    @SuppressLint("MissingPermission")
    private fun writePayloadInternal(
        gatt: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        item: QueuedCommand,
        writeType: Int,
    ): Boolean {
        val bytes = item.payload
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(char, bytes, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            char.value = bytes
            @Suppress("DEPRECATION")
            char.writeType = writeType
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(char)
        }
        if (ok) {
            Log.d(TAG, "Sent cmd=${item.rawCmd} len=${bytes.size} hex=${item.hex}")
        } else {
            reportStatus("Write failed: ${item.rawCmd} len=${bytes.size} hex=${item.hex}")
        }
        return ok
    }

    private fun handleWriteCompleted(success: Boolean) {
        mainHandler.removeCallbacks(writeStallRunnable)
        val finished = pendingWrite
        pendingWrite = null

        if (success) {
            consecutiveWriteFailures = 0
            if (finished != null && commandQueue.peekFirst() === finished) {
                commandQueue.removeFirst()
            }
            reportStatus("Sent: ${finished?.rawCmd ?: ""} [${finished?.hex ?: ""}]")
            flushQueueIfReady()
        } else {
            consecutiveWriteFailures += 1
            if (consecutiveWriteFailures >= MAX_CONSECUTIVE_WRITE_FAILURES) {
                forceReconnect("Write callback failed")
            } else {
                flushQueueIfReady()
            }
        }
    }

    private fun handleBatteryReadResult(status: Int, raw: ByteArray?, source: String = "read") {
        mainHandler.removeCallbacks(batteryTimeoutRunnable)
        awaitingBatteryRead = false

        if (status == BluetoothGatt.GATT_SUCCESS && raw != null && raw.isNotEmpty()) {
            batteryTimeouts = 0
            batteryPercent = raw[0].toInt() and 0xFF
            reportStatus("Battery updated ($source): ${batteryPercent}%")
        } else {
            batteryTimeouts += 1
            if (batteryTimeouts >= MAX_BATTERY_TIMEOUTS) {
                forceReconnect("Battery read failed ($status)")
            }
        }
        flushQueueIfReady()
    }

    @SuppressLint("MissingPermission")
    fun requestBatteryRead() {
        if (!isConnected) {
            reportStatus("Battery read skipped: not connected")
            return
        }
        if (awaitingBatteryRead || pendingWrite != null || pendingCccdDescriptor != null) {
            reportStatus(
                "Battery read busy (bat=$awaitingBatteryRead, w=${pendingWrite != null}, cccd=${pendingCccdDescriptor != null})"
            )
            return
        }
        val gatt = bluetoothGatt ?: run {
            reportStatus("Battery read skipped: gatt null")
            return
        }
        val batteryChar = gatt.getService(BATTERY_SERVICE_UUID)
            ?.getCharacteristic(BATTERY_LEVEL_UUID) ?: run {
            reportStatus("Battery read skipped: char not found")
            return
        }

        awaitingBatteryRead = true
        mainHandler.removeCallbacks(batteryTimeoutRunnable)
        mainHandler.postDelayed(batteryTimeoutRunnable, BATTERY_TIMEOUT_MS)

        val started = runCatching { gatt.readCharacteristic(batteryChar) }.getOrDefault(false)
        if (!started) {
            awaitingBatteryRead = false
            mainHandler.removeCallbacks(batteryTimeoutRunnable)
            batteryTimeouts += 1
            reportStatus("Battery read rejected (#$batteryTimeouts)")
            if (batteryTimeouts >= MAX_BATTERY_TIMEOUTS) {
                forceReconnect("Battery read rejected")
            }
        } else {
            reportStatus("Battery read requested...")
        }
    }

    fun requestBatteryRefresh(context: Context) {
        if (!isConnected) {
            requestBatteryRead()
            return
        }
        enqueueCommand(context, "B")
    }

    @SuppressLint("MissingPermission")
    private fun startCccdWriteIfNeeded(gatt: BluetoothGatt, desc: BluetoothGattDescriptor) {
        pendingCccdDescriptor = desc
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(desc)
        }
        if (!started) {
            pendingCccdDescriptor = null
            flushQueueIfReady()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED if status == BluetoothGatt.GATT_SUCCESS -> {
                        isConnecting = false
                        reportStatus("Connected, discovering services")
                        gatt.discoverServices()
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        clearTransientTimersAndFlags()
                        isConnected = false
                        isConnecting = false
                        writeChar = null
                        reportStatus("Disconnected (status=$status)")
                        gatt.close()
                        if (bluetoothGatt == gatt) bluetoothGatt = null
                        scheduleRetry()
                    }
                    else -> {
                        forceReconnect("Connection error (status=$status, state=$newState)")
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    forceReconnect("Service discovery failed ($status)")
                    return@post
                }

                val service = gatt.getService(SERVICE_UUID)
                val wChar = service?.getCharacteristic(WRITE_UUID)
                val nChar = service?.getCharacteristic(NOTIFY_UUID)
                if (wChar == null) {
                    forceReconnect("Write characteristic not found")
                    return@post
                }

                writeChar = wChar
                isConnected = true
                retryCount = 0
                consecutiveWriteFailures = 0
                batteryTimeouts = 0
                reportStatus("Ready (persistent link)")

                cccdQueue.clear()
                nChar?.let {
                    gatt.setCharacteristicNotification(it, true)
                    it.getDescriptor(CCCD_UUID)?.let { desc -> cccdQueue.addLast(desc) }
                }
                gatt.getService(BATTERY_SERVICE_UUID)
                    ?.getCharacteristic(BATTERY_LEVEL_UUID)
                    ?.let { batChar ->
                        gatt.setCharacteristicNotification(batChar, true)
                        batChar.getDescriptor(CCCD_UUID)?.let { desc -> cccdQueue.addLast(desc) }
                    }

                if (cccdQueue.isNotEmpty()) {
                    flushQueueIfReady()
                } else if (commandQueue.isNotEmpty()) {
                    flushQueueIfReady()
                } else {
                    requestBatteryRead()
                }
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            mainHandler.post {
                if (descriptor.uuid == CCCD_UUID) {
                    pendingCccdDescriptor = null
                    if (cccdQueue.isNotEmpty()) {
                        flushQueueIfReady()
                    } else if (commandQueue.isNotEmpty()) {
                        flushQueueIfReady()
                    } else {
                        requestBatteryRead()
                    }
                }
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (characteristic.uuid == WRITE_UUID) {
                mainHandler.post { handleWriteCompleted(status == BluetoothGatt.GATT_SUCCESS) }
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid == BATTERY_LEVEL_UUID) {
                @Suppress("DEPRECATION")
                val raw = characteristic.value
                mainHandler.post { handleBatteryReadResult(status, raw, "read") }
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (characteristic.uuid == BATTERY_LEVEL_UUID) {
                mainHandler.post { handleBatteryReadResult(status, value, "read") }
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (characteristic.uuid == BATTERY_LEVEL_UUID) {
                @Suppress("DEPRECATION")
                val raw = characteristic.value
                if (raw != null && raw.isNotEmpty()) {
                    mainHandler.post { handleBatteryReadResult(BluetoothGatt.GATT_SUCCESS, raw, "notify") }
                }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid == BATTERY_LEVEL_UUID && value.isNotEmpty()) {
                mainHandler.post { handleBatteryReadResult(BluetoothGatt.GATT_SUCCESS, value, "notify") }
            }
        }
    }
}