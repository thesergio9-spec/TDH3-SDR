package com.tdh3.sdr.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

/**
 * Transporte BLE GATT para TIDRADIO TD-H3 (UART0 interno a 9600 bps).
 * UUIDs nativos del TD-H3:
 *  - Servicio:  0000ff00-0000-1000-8000-00805f9b34fb
 *  - Notify/RX: 0000ff01-0000-1000-8000-00805f9b34fb
 *  - Write/TX:  0000ff02-0000-1000-8000-00805f9b34fb
 */
@SuppressLint("MissingPermission")
class BleGattTransport(
    private val context: Context
) : RadioTransport {

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager?.adapter

    private val ioMutex = Mutex()
    private val rxChannel = Channel<ByteArray>(capacity = 128)

    @Volatile
    private var gatt: BluetoothGatt? = null
    @Volatile
    private var writeChar: BluetoothGattCharacteristic? = null
    @Volatile
    private var notifyChar: BluetoothGattCharacteristic? = null
    @Volatile
    private var connectedFlag = false
    @Volatile
    private var pendingWrite: CompletableDeferred<Int>? = null

    private val prefs = context.getSharedPreferences("tdh3_ble_prefs", Context.MODE_PRIVATE)
    private var targetAddress: String? = prefs.getString("last_mac", null)
    private var activeScanCallback: ScanCallback? = null

    override val isConnected: Boolean
        get() = connectedFlag && gatt != null && writeChar != null

    override var label: String = prefs.getString("last_label", "Bluetooth BLE") ?: "Bluetooth BLE"
        private set

    val savedDeviceAddress: String?
        get() = targetAddress

    val hasSavedDevice: Boolean
        get() = !targetAddress.isNullOrBlank()

    fun setTargetDevice(address: String, name: String) {
        targetAddress = address
        label = "$name ($address)"
        prefs.edit()
            .putString("last_mac", address)
            .putString("last_label", label)
            .apply()
    }

    fun startScan(onDeviceFound: (BleDeviceItem) -> Unit): Result<Unit> = runCatching {
        val btAdapter = adapter ?: error("Este dispositivo no tiene Bluetooth.")
        if (!btAdapter.isEnabled) error("Activá Bluetooth en el teléfono primero.")
        val scanner = btAdapter.bluetoothLeScanner ?: error("Escáner BLE no disponible.")

        stopScan()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val name = result.scanRecord?.deviceName ?: dev.name ?: return
                val hasTdH3Service = result.scanRecord?.serviceUuids?.any {
                    it.uuid == TD_H3_SERVICE_UUID || it.uuid == ALT_FFE0_SERVICE_UUID
                } == true
                val upper = name.uppercase()
                val likely = hasTdH3Service ||
                    upper.contains("TD-H3") ||
                    upper.contains("TDH3") ||
                    upper.contains("TID") ||
                    upper.contains("KIT") ||
                    upper.contains("H3") ||
                    upper.contains("WALKIE")

                onDeviceFound(
                    BleDeviceItem(
                        name = name,
                        address = dev.address,
                        rssi = result.rssi,
                        isLikelyTdH3 = likely
                    )
                )
            }
        }
        activeScanCallback = cb
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, cb)
    }

    fun stopScan() {
        val cb = activeScanCallback ?: return
        activeScanCallback = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
    }

    override suspend fun connect(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            stopScan()
            disconnect()

            val btAdapter = adapter ?: error("Bluetooth no disponible.")
            if (!btAdapter.isEnabled) error("Activá Bluetooth en el teléfono.")
            val addr = targetAddress ?: error("Seleccioná primero tu radio TD-H3 en la lista BLE.")
            val device = btAdapter.getRemoteDevice(addr)

            val readyDeferred = CompletableDeferred<Result<Unit>>()

            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    Log.d(TAG, "onConnectionStateChange status=$status newState=$newState")
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        // Pedir MTU primero y descubrir servicios en onMtuChanged (evita carrera GATT)
                        if (!g.requestMtu(247)) {
                            g.discoverServices()
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        connectedFlag = false
                        pendingWrite?.complete(-1)
                        if (!readyDeferred.isCompleted) {
                            readyDeferred.complete(Result.failure(IOException("BLE desconectado (status=$status)")))
                        }
                    }
                }

                override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                    Log.d(TAG, "onMtuChanged mtu=$mtu status=$status")
                    g.discoverServices()
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    Log.d(TAG, "onServicesDiscovered status=$status services=${g.services.size}")
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        readyDeferred.complete(Result.failure(IOException("Error descubriendo servicios BLE ($status)")))
                        return
                    }
                    g.services.forEach { svc ->
                        val chars = svc.characteristics.joinToString { c ->
                            "${c.uuid.toString().substring(4, 8)}(props=0x${c.properties.toString(16)})"
                        }
                        Log.d(TAG, "  svc=${svc.uuid} chars=[$chars]")
                    }
                    val (wChar, nChar) = resolveCharacteristics(g)
                    if (wChar == null || nChar == null) {
                        readyDeferred.complete(
                            Result.failure(IOException("No se encontraron características BLE UART (0xFF00/0xFF01/0xFF02) en la radio."))
                        )
                        return
                    }
                    Log.d(TAG, "Selected write=${wChar.uuid}(0x${wChar.properties.toString(16)}) notify=${nChar.uuid}(0x${nChar.properties.toString(16)})")
                    writeChar = wChar
                    notifyChar = nChar
                    g.setCharacteristicNotification(nChar, true)

                    val cccd = nChar.getDescriptor(CCCD_UUID)
                    if (cccd != null) {
                        val enableVal = if ((nChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        } else {
                            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        }
                        writeDescriptorCompat(g, cccd, enableVal)
                    } else {
                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                        connectedFlag = true
                        readyDeferred.complete(Result.success(Unit))
                    }
                }

                override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                    Log.d(TAG, "onDescriptorWrite uuid=${descriptor.uuid} status=$status")
                    if (!readyDeferred.isCompleted) {
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                            connectedFlag = true
                            readyDeferred.complete(Result.success(Unit))
                        } else {
                            readyDeferred.complete(Result.failure(IOException("Error habilitando notificaciones BLE ($status)")))
                        }
                    }
                }

                override fun onCharacteristicWrite(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    Log.d(TAG, "onCharacteristicWrite uuid=${characteristic.uuid} status=$status")
                    pendingWrite?.complete(status)
                }

                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    Log.d(TAG, "RX notify (${value.size}B): ${TdH3SdrProtocol.toHex(value)}")
                    if (characteristic.uuid == notifyChar?.uuid && value.isNotEmpty()) {
                        rxChannel.trySend(value.copyOf())
                    }
                }

                @Deprecated("Deprecated in API 33")
                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        @Suppress("DEPRECATION")
                        val v = characteristic.value
                        if (characteristic.uuid == notifyChar?.uuid && v != null && v.isNotEmpty()) {
                            Log.d(TAG, "RX notify legacy (${v.size}B): ${TdH3SdrProtocol.toHex(v)}")
                            rxChannel.trySend(v.copyOf())
                        }
                    }
                }
            }

            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, callback)
            }

            val res = withTimeoutOrNull(12_000L) { readyDeferred.await() }
                ?: Result.failure(IOException("Timeout conectando por BLE al TD-H3."))
            res.getOrThrow()
            // Pequeña espera para que se estabilice el intervalo de conexión BLE
            delay(200L)
            drainRx()
        }.onFailure {
            disconnect()
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        // Cerrar inmediatamente sin esperar ioMutex para evitar bloqueos de UI
        connectedFlag = false
        pendingWrite?.complete(-1)
        pendingWrite = null
        val activeGatt = gatt
        gatt = null
        writeChar = null
        notifyChar = null
        runCatching { activeGatt?.disconnect() }
        runCatching { activeGatt?.close() }
        drainRx()
    }

    private fun drainRx() {
        while (rxChannel.tryReceive().isSuccess) {
            // discard stale notifications
        }
    }

    override suspend fun exchange(
        tx: ByteArray,
        expectedRxLen: Int,
        timeoutMs: Long
    ): ByteArray = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val g = gatt ?: throw IOException("BLE desconectado")
            val wChar = writeChar ?: throw IOException("Característica TX BLE no disponible")
            if (!connectedFlag) throw IOException("Enlace BLE cerrado")

            require(tx.size >= 2) { "Trama TX demasiado corta" }
            val expectedCmd = tx[1]

            drainRx()

            Log.d(TAG, "TX (${tx.size}B): ${TdH3SdrProtocol.toHex(tx)} expect=$expectedRxLen")
            val writeDeferred = CompletableDeferred<Int>()
            pendingWrite = writeDeferred
            val started = writeCharCompat(g, wChar, tx)
            if (!started) {
                pendingWrite = null
                throw IOException("Fallo iniciando escritura BLE")
            }
            val writeStatus = withTimeoutOrNull(1_500L) { writeDeferred.await() }
            pendingWrite = null
            if (writeStatus != null && writeStatus != BluetoothGatt.GATT_SUCCESS) {
                throw IOException("Error escritura BLE (status=$writeStatus)")
            }

            // En BLE cada bin llega como notificación de 2 bytes (~15 ms/bin)
            val acc = ByteArrayOutputStream(expectedRxLen + 32)
            val effectiveTimeout = timeoutMs + 2_200L
            val deadline = System.currentTimeMillis() + effectiveTimeout

            while (connectedFlag) {
                val aligned = TdH3SdrProtocol.extractAlignedFrame(
                    acc.toByteArray(),
                    expectedCmd = expectedCmd,
                    expectedLen = expectedRxLen
                )
                if (aligned != null) {
                    TdH3SdrProtocol.checkNotRejected(aligned)
                    return@withLock aligned
                }

                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break

                val chunk = withTimeoutOrNull(remaining.coerceAtMost(120L)) { rxChannel.receive() }
                if (chunk != null) {
                    acc.write(chunk)
                }
            }

            // Dejar drenar notificaciones rezagadas antes del próximo reintento
            delay(120L)
            drainRx()
            throw IOException(
                "Timeout BLE esperando trama 0x${expectedCmd.toInt().and(0xFF).toString(16)} " +
                    "($expectedRxLen bytes; recibidos ${acc.size()})"
            )
        }
    }

    private fun resolveCharacteristics(g: BluetoothGatt): Pair<BluetoothGattCharacteristic?, BluetoothGattCharacteristic?> {
        g.getService(TD_H3_SERVICE_UUID)?.let { svc ->
            val n = svc.getCharacteristic(TD_H3_NOTIFY_UUID)
            val w = svc.getCharacteristic(TD_H3_WRITE_UUID)
            if (w != null && n != null) return w to n
        }

        g.getService(ALT_FFE0_SERVICE_UUID)?.let { svc ->
            val ch = svc.getCharacteristic(ALT_FFE1_CHAR_UUID)
            if (ch != null) return ch to ch
        }

        for (svc in g.services) {
            var w: BluetoothGattCharacteristic? = null
            var n: BluetoothGattCharacteristic? = null
            for (ch in svc.characteristics) {
                val props = ch.properties
                if (w == null && ((props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
                        (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                ) {
                    w = ch
                }
                if (n == null && ((props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                        (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0)
                ) {
                    n = ch
                }
            }
            if (w != null && n != null) return w to n
        }
        return null to null
    }

    private fun writeDescriptorCompat(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(descriptor, value)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(descriptor)
        }
    }

    private fun writeCharCompat(g: BluetoothGatt, ch: BluetoothGattCharacteristic, data: ByteArray): Boolean {
        // Preferir WRITE_TYPE_DEFAULT cuando esté soportado para confirmación explícita GATT
        val writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, data, writeType) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = writeType
            @Suppress("DEPRECATION")
            ch.value = data
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
    }

    companion object {
        private const val TAG = "TdH3Ble"
        val TD_H3_SERVICE_UUID: UUID = UUID.fromString("0000ff00-0000-1000-8000-00805f9b34fb")
        val TD_H3_NOTIFY_UUID: UUID = UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb")
        val TD_H3_WRITE_UUID: UUID = UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb")
        val ALT_FFE0_SERVICE_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        val ALT_FFE1_CHAR_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
