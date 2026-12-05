package com.tdh3.sdr.protocol

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.Ch34xSerialDriver
import com.hoho.android.usbserial.driver.Cp21xxSerialDriver
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.ProlificSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException

class UsbSerialTransport(
    private val context: Context
) : RadioTransport {

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val ioMutex = Mutex()
    private var port: UsbSerialPort? = null

    override val isConnected: Boolean
        get() = port?.isOpen == true

    override var label: String = "USB-C OTG"
        private set

    private fun buildProber(): UsbSerialProber {
        val table = UsbSerialProber.getDefaultProbeTable()
        table.addProduct(0x1A86, 0x7523, Ch34xSerialDriver::class.java)
        table.addProduct(0x1A86, 0x5523, Ch34xSerialDriver::class.java)
        table.addProduct(0x10C4, 0xEA60, Cp21xxSerialDriver::class.java)
        table.addProduct(0x0403, 0x6001, FtdiSerialDriver::class.java)
        table.addProduct(0x067B, 0x2303, ProlificSerialDriver::class.java)
        return UsbSerialProber(table)
    }

    private fun hasCdcCommInterface(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_COMM) {
                return true
            }
        }
        return false
    }

    override suspend fun connect(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            disconnect()
            val drivers: List<UsbSerialDriver> = buildProber().findAllDrivers(usbManager)
                .ifEmpty {
                    // Fallback seguro: solo dispositivos que declaran interfaz CDC-ACM (USB_CLASS_COMM)
                    val fallbackTable = ProbeTable()
                    usbManager.deviceList.values
                        .filter(::hasCdcCommInterface)
                        .forEach { dev ->
                            fallbackTable.addProduct(dev.vendorId, dev.productId, CdcAcmSerialDriver::class.java)
                        }
                    UsbSerialProber(fallbackTable).findAllDrivers(usbManager)
                }

            val driver = drivers.firstOrNull()
                ?: error("No se detectó ningún dispositivo USB-Serial en el puerto USB-C OTG.")

            val device = driver.device
            if (!usbManager.hasPermission(device)) {
                val granted = requestPermission(device)
                if (!granted) {
                    error("Permiso USB denegado por el usuario.")
                }
            }

            val connection = usbManager.openDevice(device)
                ?: error("No se pudo abrir la conexión USB con ${device.deviceName}.")

            val serialPort = driver.ports.firstOrNull()
                ?: error("El dispositivo USB no expone ningún puerto serial.")

            serialPort.open(connection)
            serialPort.setParameters(
                38400,
                8,
                UsbSerialPort.STOPBITS_1,
                UsbSerialPort.PARITY_NONE
            )
            serialPort.dtr = true
            serialPort.rts = true

            drainInputBuffer(serialPort)

            port = serialPort
            label = device.productName ?: "TD-H3 USB (${String.format("%04X:%04X", device.vendorId, device.productId)})"
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            runCatching { port?.close() }
            port = null
        }
    }

    private fun drainInputBuffer(activePort: UsbSerialPort) {
        val junk = ByteArray(128)
        for (i in 0 until 4) {
            val n = runCatching { activePort.read(junk, 8) }.getOrDefault(0)
            if (n <= 0) break
        }
    }

    override suspend fun exchange(
        tx: ByteArray,
        expectedRxLen: Int,
        timeoutMs: Long
    ): ByteArray = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val activePort = port ?: throw IOException("Puerto USB-Serial cerrado")
            require(tx.size >= 2) { "Trama TX demasiado corta" }
            val expectedCmd = tx[1]

            // Vaciar bytes residuales antes de enviar para evitar desalineación de tramas
            drainInputBuffer(activePort)

            activePort.write(tx, timeoutMs.toInt())

            val acc = ByteArrayOutputStream(expectedRxLen + 16)
            val chunk = ByteArray(maxOf(expectedRxLen, 64))
            val deadline = System.currentTimeMillis() + timeoutMs

            while (true) {
                val aligned = TdH3SdrProtocol.extractAlignedFrame(
                    acc.toByteArray(),
                    expectedCmd = expectedCmd,
                    expectedLen = expectedRxLen
                )
                if (aligned != null) {
                    TdH3SdrProtocol.checkNotRejected(aligned)
                    return@withLock aligned
                }

                val remainingMs = deadline - System.currentTimeMillis()
                if (remainingMs <= 0L) {
                    break
                }
                val n = activePort.read(chunk, remainingMs.coerceAtMost(120L).toInt())
                if (n > 0) {
                    acc.write(chunk, 0, n)
                }
            }

            throw IOException(
                "Timeout esperando trama 0x${expectedCmd.toInt().and(0xFF).toString(16)} " +
                    "($expectedRxLen bytes; recibidos ${acc.size()})"
            )
        }
    }

    private suspend fun requestPermission(device: UsbDevice): Boolean {
        val action = "${context.packageName}.USB_PERMISSION"
        val deferred = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == action) {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    deferred.complete(granted)
                }
            }
        }

        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }

        return try {
            // En Android 14+ (targetSdk 34+), PendingIntent mutable requiere Intent explícito (setPackage)
            val explicitIntent = Intent(action).setPackage(context.packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(context, 0, explicitIntent, flags)
            usbManager.requestPermission(device, pi)
            withTimeoutOrNull(15_000L) { deferred.await() } ?: false
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }
}
