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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

/**
 * Transporte BLE GATT para TIDRADIO TD-H3 (UART0 interno).
 * UUIDs nativos del TD-H3:
 *  - Servicio: 0000ff00-0000-1000-8000-00805f9b34fb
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
    private val rxChannel = Channel<ByteArray>(capacity = 64)

    @Volatile
    private var gatt: BluetoothGatt? = null
    @Volatile
    private var writeChar: BluetoothGattCharacteristic? = null
    @Volatile
    private var notifyChar: BluetoothGattCharacteristic? = null
    @Volatile
    private var connectedFlag = false

    private var targetAddress: String? = null
    private var activeScanCallback: ScanCallback? = null

    override val isConnected: Boolean
        get() = connectedFlag && gatt != null && writeChar != null

    override var label: String = "Bluetooth BLE"
        private set

    fun setTargetDevice(address: String, name: String) {
        targetAddress = address
        label = "$name ($address)"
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
            var cccdDeferred: CompletableDeferred<Boolean>? = null

            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        g.requestMtu(247)
                        g.discoverServices()
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        connectedFlag = false
                        if (!readyDeferred.isCompleted) {
                            readyDeferred.complete(Result.failure(IOException("BLE desconectado (status=$status)")))
                        }
                    }
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        readyDeferred.complete(Result.failure(IOException("Error descubriendo servicios BLE ($status)")))
                        return
                    }
                    val (wChar, nChar) = resolveCharacteristics(g)
                    if (wChar == null || nChar == null) {
                        readyDeferred.complete(
                            Result.failure(IOException("No se encontraron características BLE UART (0xFF00/0xFF01/0xFF02) en la radio."))
                        )
                        return
                    }
                    writeChar = wChar
                    notifyChar = nChar
                    g.setCharacteristicNotification(nChar, true)

                    val cccd = nChar.getDescriptor(CCCD_UUID)
                    if (cccd != null) {
                        cccdDeferred = CompletableDeferred()
                        writeDescriptorCompat(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        connectedFlag = true
                        readyDeferred.complete(Result.success(Unit))
                    }
                }

                override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                    cccdDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
                    if (!readyDeferred.isCompleted) {
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            connectedFlag = true
                            readyDeferred.complete(Result.success(Unit))
                        } else {
                            readyDeferred.complete(Result.failure(IOException("Error habilitando notificaciones BLE ($status)")))
                        }
                    }
                }

                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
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
            drainRx()
        }.onFailure {
            disconnect()
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            connectedFlag = false
            writeChar = null
            notifyChar = null
            runCatching { gatt?.disconnect() }
            runCatching { gatt?.close() }
            gatt = null
            drainRx()
        }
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

            val ok = writeCharCompat(g, wChar, tx)
            if (!ok) {
                throw IOException("Fallo escribiendo trama por BLE")
            }

            val acc = ByteArrayOutputStream(expectedRxLen + 32)
            // BLE tiene mayor latencia que USB-Serial, dar margen extra
            val effectiveTimeout = timeoutMs + 1_200L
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

                val chunk = withTimeoutOrNull(remaining.coerceAtMost(150L)) { rxChannel.receive() }
                if (chunk != null) {
                    acc.write(chunk)
                }
            }

            throw IOException(
                "Timeout BLE esperando trama 0x${expectedCmd.toInt().and(0xFF).toString(16)} " +
                    "($expectedRxLen bytes; recibidos ${acc.size()})"
            )
        }
    }

    private fun resolveCharacteristics(g: BluetoothGatt): Pair<BluetoothGattCharacteristic?, BluetoothGattCharacteristic?> {
        // 1. Servicio nativo TIDRADIO TD-H3 (0xFF00 -> 0xFF01 notify, 0xFF02 write)
        g.getService(TD_H3_SERVICE_UUID)?.let { svc ->
            val n = svc.getCharacteristic(TD_H3_NOTIFY_UUID)
            val w = svc.getCharacteristic(TD_H3_WRITE_UUID)
            if (w != null && n != null) return w to n
        }

        // 2. Servicio HM-10 / FFE0 común en módulos BLE-UART
        g.getService(ALT_FFE0_SERVICE_UUID)?.let { svc ->
            val ch = svc.getCharacteristic(ALT_FFE1_CHAR_UUID)
            if (ch != null) return ch to ch
        }

        // 3. Fallback dinámico: primer servicio vendor con par write + notify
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
        val writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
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
        val TD_H3_SERVICE_UUID: UUID = UUID.fromString("0000ff00-0000-1000-8000-00805f9b34fb")
        val TD_H3_NOTIFY_UUID: UUID = UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb")
        val TD_H3_WRITE_UUID: UUID = UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb")
        val ALT_FFE0_SERVICE_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        val ALT_FFE1_CHAR_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
