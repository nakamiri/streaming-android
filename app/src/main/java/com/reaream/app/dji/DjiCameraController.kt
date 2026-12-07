// Ported from Moblin (https://github.com/eerimoq/moblin), Copyright (c) 2023 Erik Moqvist, MIT License.
// The scanning part follows Moblin's DjiDeviceScanner by Spillmaker.
package com.reaream.app.dji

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
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class DjiDiscoveredCamera(val address: String, val name: String?, val model: DjiModel)

data class DjiControlStatus(
    val state: DjiState = DjiState.IDLE,
    val batteryPercentage: Int? = null,
    /** Why the last attempt ended, for the user; cleared by the next start. */
    val error: String? = null,
    /** When the camera accepted the start, in [android.os.SystemClock.elapsedRealtime]; null unless streaming. */
    val streamingSinceMs: Long? = null,
)

object DjiPermissions {
    fun required(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun granted(context: Context): Boolean = required().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
}

/**
 * Talks to one DJI camera over BLE: finds it, pairs, and runs a [DjiStreamSession] on it.
 * Everything runs on the main thread; GATT callbacks are posted there.
 */
@SuppressLint("MissingPermission")
class DjiCameraController(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    private val _status = MutableStateFlow(DjiControlStatus())
    val status: StateFlow<DjiControlStatus> = _status.asStateFlow()

    private val _discovered = MutableStateFlow<List<DjiDiscoveredCamera>>(emptyList())
    val discovered: StateFlow<List<DjiDiscoveredCamera>> = _discovered.asStateFlow()

    private val _discovering = MutableStateFlow(false)
    val discovering: StateFlow<Boolean> = _discovering.asStateFlow()

    private var session: DjiStreamSession? = null
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var maxWriteSize = DEFAULT_ATT_MTU - 3
    private var findScan: ScanCallback? = null

    private var mtuNegotiated = false
    private var servicesRequested = false

    private val ops = ArrayDeque<GattOp>()
    private var opInFlight = false
    private var busyRetries = 0

    private val startTimeout = Runnable { fail(timeoutMessage(_status.value.state)) }
    private val stopTimeout = Runnable { finish(error = null) }
    private val stopDiscoveryRunnable = Runnable { stopDiscovery() }
    private val pumpRunnable = Runnable { pump() }
    private val opDoneRunnable = Runnable { opDone() }

    // Turning Bluetooth off ends the connection without a disconnect callback.
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state != BluetoothAdapter.STATE_TURNING_OFF && state != BluetoothAdapter.STATE_OFF) return
            stopDiscovery()
            if (session != null) onDisconnected(status = -1)
        }
    }

    init {
        ContextCompat.registerReceiver(
            context,
            bluetoothStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    // ---- Picking a camera ----

    /** Lists nearby DJI cameras in [discovered]; returns why it cannot, or null. */
    fun startDiscovery(): String? {
        bluetoothProblem()?.let { return it }
        if (_discovering.value) return null
        if (!scanAllowed()) return "検索を続けて行いすぎました。30 秒ほど待ってからもう一度お試しください。"
        if (session == null && _status.value.error != null) _status.value = _status.value.copy(error = null)
        _discovered.value = emptyList()
        val scanner = adapter?.bluetoothLeScanner ?: return "Bluetooth をオンにしてください。"
        recordScan()
        scanner.startScan(djiFilters(), scanSettings(), discoveryCallback)
        _discovering.value = true
        handler.postDelayed(stopDiscoveryRunnable, DISCOVERY_MS)
        return null
    }

    fun stopDiscovery() {
        handler.removeCallbacks(stopDiscoveryRunnable)
        if (!_discovering.value) return
        _discovering.value = false
        runCatching { adapter?.bluetoothLeScanner?.stopScan(discoveryCallback) }
    }

    private val discoveryCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val camera = cameraFrom(result) ?: return
            handler.post {
                if (_discovered.value.none { it.address == camera.address }) {
                    Log.i(TAG, "Found ${camera.model} ${camera.address}")
                    _discovered.value = _discovered.value + camera
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "Discovery scan failed: $errorCode")
            handler.post {
                stopDiscovery()
                if (session == null) _status.value = _status.value.copy(error = "カメラの検索を始められませんでした（$errorCode）。")
            }
        }
    }

    // ---- Live stream ----

    /** Asks the camera at [address] to stream; progress and failures show in [status]. */
    fun start(address: String, request: DjiStartRequest) {
        // Over a stream the camera may have dropped, start again: the sequence begins by stopping it.
        if (session != null && session?.state != DjiState.STREAMING) return
        // A refused start leaves a running stream as it is.
        (bluetoothProblem() ?: request.problem())?.let {
            _status.value = _status.value.copy(error = it)
            return
        }
        close()
        stopDiscovery()
        session = DjiStreamSession(request, ::write)
        _status.value = DjiControlStatus(state = DjiState.DISCOVERING)
        handler.postDelayed(startTimeout, START_TIMEOUT_MS)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (result.device.address != address) return
                handler.post { if (findScan === this) connect(result.device) }
            }

            override fun onScanFailed(errorCode: Int) {
                handler.post { if (findScan === this) fail("Bluetooth の検索を始められませんでした（$errorCode）。") }
            }
        }
        val bluetooth = adapter ?: return fail("Bluetooth をオンにしてください。")
        val scanner = bluetooth.bluetoothLeScanner ?: return fail("Bluetooth をオンにしてください。")
        // Android drops the results of a sixth scan in 30 seconds without a word, so past that the camera is dialed blind.
        if (!scanAllowed(reserve = 0)) {
            Log.i(TAG, "Scan budget used up, connecting without scanning")
            connect(bluetooth.getRemoteDevice(address))
            return
        }
        findScan = callback
        recordScan()
        // Connecting only to an advertising camera: one that is off would otherwise be waited on in silence.
        scanner.startScan(djiFilters(), scanSettings(), callback)
    }

    /** [reserve] scans are kept back, so that a start right after searching can still scan. */
    private fun scanAllowed(reserve: Int = 1): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        while (scanStarts.isNotEmpty() && now - scanStarts.first() > SCAN_WINDOW_MS) scanStarts.removeFirst()
        return scanStarts.size < MAX_SCANS_PER_WINDOW - reserve
    }

    private fun recordScan() {
        scanStarts.addLast(android.os.SystemClock.elapsedRealtime())
    }

    /** Stops watching Bluetooth; for when the owner goes away. */
    fun release() {
        runCatching { context.unregisterReceiver(bluetoothStateReceiver) }
    }

    /** Asks the camera to stop streaming, then lets it go. */
    fun stop() {
        val session = session ?: return
        handler.removeCallbacks(startTimeout)
        if (writeCharacteristic == null || session.state == DjiState.CONNECTING) {
            finish(error = null)
            return
        }
        session.stop()
        publish()
        handler.postDelayed(stopTimeout, STOP_TIMEOUT_MS)
    }

    private fun connect(device: BluetoothDevice) {
        stopFindScan()
        Log.i(TAG, "Connecting to ${device.address}")
        _status.value = _status.value.copy(state = DjiState.CONNECTING)
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (gatt !== this@DjiCameraController.gatt) return@post
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        // Frames are longer than the default 20 bytes a write can carry.
                        if (!gatt.requestMtu(REQUESTED_MTU)) {
                            servicesRequested = true
                            gatt.discoverServices()
                        }
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> onDisconnected(status)
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                if (gatt !== this@DjiCameraController.gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    maxWriteSize = mtu - 3
                    mtuNegotiated = true
                }
                Log.i(TAG, "MTU $mtu (status $status)")
                // The camera may negotiate too, and a second discovery would enable notifications twice.
                if (!servicesRequested) {
                    servicesRequested = true
                    gatt.discoverServices()
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            handler.post {
                if (gatt !== this@DjiCameraController.gatt) return@post
                // A failed discovery leaves the list empty, which would read as an unsupported camera.
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "Service discovery failed: $status")
                    return@post fail("カメラとの接続が切れました。もう一度お試しください。")
                }
                onServices(gatt)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (gatt !== this@DjiCameraController.gatt) return@post
                opDone()
                if (descriptor.characteristic.uuid == FFF4 && status != BluetoothGatt.GATT_SUCCESS) {
                    fail("カメラからの通知を有効にできませんでした（$status）。")
                } else if (descriptor.characteristic.uuid == FFF4) {
                    session?.onNotificationsReady()
                    publish()
                }
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            handler.post {
                if (gatt !== this@DjiCameraController.gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "Write status $status")
                opDone()
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val copy = value.copyOf()
            handler.post { if (gatt === this@DjiCameraController.gatt) onNotification(copy) }
        }

        @Deprecated("Called before Android 13 only")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val copy = c.value?.copyOf() ?: return
            handler.post { if (gatt === this@DjiCameraController.gatt) onNotification(copy) }
        }
    }

    private fun onServices(gatt: BluetoothGatt) {
        val characteristics = gatt.services.flatMap { it.characteristics }
        val fff4 = characteristics.firstOrNull { it.uuid == FFF4 }
        writeCharacteristic = characteristics.firstOrNull { it.uuid == FFF5 }
        if (fff4 == null || writeCharacteristic == null) {
            fail("このカメラは配信の操作に対応していません。")
            return
        }
        // FFF4 last: the pairing check goes out once its notifications are on, after every other descriptor write.
        val notifying = characteristics.filter {
            it.properties and (PROPERTY_NOTIFY or PROPERTY_INDICATE) != 0 && it.uuid != FFF4
        } + fff4
        for (c in notifying) enqueue(GattOp.EnableNotifications(c))
    }

    private fun onNotification(value: ByteArray) {
        val session = session ?: return
        val message = DjiMessage.decode(value)
        if (message == null) {
            Log.d(TAG, "Discarding ${value.size} bytes that are not a frame")
            return
        }
        val before = session.state
        // While streaming the camera reports several times a second; only the setup is worth logging.
        if (before != DjiState.STREAMING) Log.d(TAG, "Received ${message.describe()}")
        session.onMessage(message)
        if (session.state != before) Log.i(TAG, "$before -> ${session.state}")
        when (session.state) {
            DjiState.WIFI_SETUP_FAILED -> fail(
                "カメラが Wi-Fi につながりませんでした。ネットワーク名とパスワードを確かめてください。",
            )
            DjiState.IDLE -> finish(error = null)
            DjiState.STREAMING -> {
                handler.removeCallbacks(startTimeout)
                publish()
            }
            else -> publish()
        }
    }

    private fun onDisconnected(status: Int) {
        Log.i(TAG, "Disconnected (status $status) in ${_status.value.state}")
        val error = when (_status.value.state) {
            DjiState.STOPPING_STREAM -> null
            DjiState.STREAMING -> "カメラとの Bluetooth 接続が切れました。カメラの配信は続いていることがあります。"
            DjiState.CONNECTING -> "カメラにつながりませんでした。電源を入れて近くに置いてください。"
            else -> "カメラとの接続が切れました。"
        }
        finish(error)
    }

    private fun write(message: DjiMessage, sensitive: Boolean) {
        Log.d(TAG, if (sensitive) "Send Wi-Fi settings" else "Send ${message.describe()}")
        enqueue(GattOp.Write(message.encode()))
    }

    // ---- GATT operations, one at a time ----

    private sealed class GattOp {
        class EnableNotifications(val characteristic: BluetoothGattCharacteristic) : GattOp()
        class Write(val value: ByteArray) : GattOp()
    }

    private fun enqueue(op: GattOp) {
        ops.addLast(op)
        pump()
    }

    private fun opDone() {
        opInFlight = false
        busyRetries = 0
        pump()
    }

    private fun pump() {
        val gatt = gatt ?: return
        if (opInFlight) return
        val op = ops.firstOrNull() ?: return
        val started = when (op) {
            is GattOp.EnableNotifications -> enableNotifications(gatt, op.characteristic)
            is GattOp.Write -> {
                if (op.value.size > maxWriteSize) {
                    fail(
                        if (mtuNegotiated) {
                            "Bluetooth で一度に送れる大きさを超えました。送り先の URL を短くしてください。"
                        } else {
                            "カメラと一度に送れる大きさを決められませんでした。"
                        },
                    )
                    return
                }
                writeValue(gatt, op.value)
            }
        }
        if (started) {
            ops.removeFirst()
            opInFlight = true
        } else if (++busyRetries > MAX_BUSY_RETRIES) {
            fail("カメラへの送信に失敗しました。")
        } else {
            handler.postDelayed(pumpRunnable, BUSY_RETRY_MS)
        }
    }

    private fun enableNotifications(gatt: BluetoothGatt, c: BluetoothGattCharacteristic): Boolean {
        val descriptor = c.getDescriptor(CCCD) ?: return true.also { handler.post(opDoneRunnable) }
        if (!gatt.setCharacteristicNotification(c, true)) return false
        val value = if (c.properties and PROPERTY_NOTIFY != 0) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    private fun writeValue(gatt: BluetoothGatt, value: ByteArray): Boolean {
        val c = writeCharacteristic ?: return false
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(c, value, type) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = type
            @Suppress("DEPRECATION")
            c.value = value
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(c)
        }
    }

    // ---- Ending ----

    private fun fail(error: String) {
        Log.w(TAG, "Failed in ${_status.value.state}: $error")
        finish(error)
    }

    private fun finish(error: String?) {
        close()
        _status.value = DjiControlStatus(error = error)
    }

    private fun close() {
        handler.removeCallbacks(startTimeout)
        handler.removeCallbacks(stopTimeout)
        handler.removeCallbacks(pumpRunnable)
        handler.removeCallbacks(opDoneRunnable)
        stopFindScan()
        ops.clear()
        opInFlight = false
        busyRetries = 0
        gatt?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        gatt = null
        writeCharacteristic = null
        maxWriteSize = DEFAULT_ATT_MTU - 3
        mtuNegotiated = false
        servicesRequested = false
        session = null
    }

    private fun stopFindScan() {
        val scan = findScan ?: return
        findScan = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scan) }
    }

    private fun publish() {
        val session = session ?: return
        val since = if (session.state == DjiState.STREAMING) {
            _status.value.streamingSinceMs ?: android.os.SystemClock.elapsedRealtime()
        } else {
            null
        }
        // Keeps a refused restart's reason; a new start begins from a fresh status.
        _status.value = _status.value.copy(
            state = session.state,
            batteryPercentage = session.batteryPercentage,
            streamingSinceMs = since,
        )
    }

    private fun bluetoothProblem(): String? = when {
        !DjiPermissions.granted(context) -> "Bluetooth の権限を許可してください。"
        adapter?.isEnabled != true -> "Bluetooth をオンにしてください。"
        // Before Android 12 a BLE scan returns nothing while location is off.
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            context.getSystemService(LocationManager::class.java)
                ?.let { LocationManagerCompat.isLocationEnabled(it) } == false ->
            "位置情報をオンにしてください。Android 11 以前では Bluetooth の検索に要ります。"
        else -> null
    }

    private fun timeoutMessage(state: DjiState): String = when (state) {
        DjiState.DISCOVERING -> "カメラが見つかりません。カメラの電源を入れ、近くに置いてください。"
        DjiState.PAIRING -> "カメラでペアリングが許可されませんでした。"
        DjiState.STARTING_STREAM -> "カメラが配信を始めませんでした。Wi-Fi と送り先の URL を確かめてください。"
        else -> "カメラから応答がありません。"
    }

    companion object {
        private const val TAG = "DjiCamera"
        private val FFF4: UUID = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
        private val FFF5: UUID = UUID.fromString("0000fff5-0000-1000-8000-00805f9b34fb")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val PROPERTY_NOTIFY = BluetoothGattCharacteristic.PROPERTY_NOTIFY
        private const val PROPERTY_INDICATE = BluetoothGattCharacteristic.PROPERTY_INDICATE
        private const val DEFAULT_ATT_MTU = 23
        private const val REQUESTED_MTU = 517
        private const val START_TIMEOUT_MS = 60_000L
        private const val STOP_TIMEOUT_MS = 10_000L
        private const val DISCOVERY_MS = 30_000L
        private const val BUSY_RETRY_MS = 50L
        private const val MAX_BUSY_RETRIES = 40
        private const val SCAN_WINDOW_MS = 30_000L
        // Android drops the results of any further scan in the window.
        private const val MAX_SCANS_PER_WINDOW = 5

        // Android counts scans per app, across controllers; a new screen or view model must not forget them.
        private val scanStarts = ArrayDeque<Long>()

        private fun djiFilters(): List<ScanFilter> = DjiModel.COMPANY_IDS.map {
            ScanFilter.Builder().setManufacturerData(it, byteArrayOf()).build()
        }

        private fun scanSettings(): ScanSettings =
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()

        private fun cameraFrom(result: ScanResult): DjiDiscoveredCamera? {
            val record = result.scanRecord ?: return null
            val data = DjiModel.COMPANY_IDS.firstNotNullOfOrNull { record.getManufacturerSpecificData(it) }
                ?: return null
            return DjiDiscoveredCamera(result.device.address, record.deviceName, DjiModel.fromManufacturerData(data))
        }
    }
}
