package com.tdh3.sdr.protocol

import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Simulador RF v2 que responde exactamente con el protocolo binario 'S' de H3_250317_SDR.BIN,
 * incluyendo barrido por lotes (0x06/0x07), restauración RX (0x08), guardia TX (0xEE) y protección Reg 0x30/0x36.
 */
class SimulatorTransport : RadioTransport {

    private var connected = false
    private var vfoRxFreqHz = 146_520_000L
    private var currentFreqHz = 146_520_000L
    private var sweepStartHz = 145_000_000L
    private var currentMod = Modulation.FM
    private var tick = 0L

    @Volatile
    var simulatedTxActive: Boolean = false

    private val registers = IntArray(128).apply {
        this[0x13] = 0x03BE
        this[0x30] = 0xBFF1
        this[0x37] = 0x1F0F
        this[0x43] = 0x3028
        this[0x47] = 0x6140
        this[0x64] = 0x0018
        this[0x67] = 0x0062
    }

    private data class VirtualSignal(
        val centerHz: Long,
        val bwHz: Long,
        val peakDbm: Float
    )

    private val signals = listOf(
        VirtualSignal(18_100_000L, 12_000L, -82f),
        VirtualSignal(27_185_000L, 15_000L, -78f),
        VirtualSignal(121_500_000L, 25_000L, -72f),
        VirtualSignal(122_800_000L, 25_000L, -88f),
        VirtualSignal(145_200_000L, 20_000L, -68f),
        VirtualSignal(146_520_000L, 18_000L, -58f),
        VirtualSignal(146_940_000L, 20_000L, -74f),
        VirtualSignal(162_400_000L, 20_000L, -62f),
        VirtualSignal(255_550_000L, 30_000L, -79f),
        VirtualSignal(435_000_000L, 25_000L, -66f),
        VirtualSignal(433_920_000L, 40_000L, -75f),
        VirtualSignal(462_625_000L, 16_000L, -64f)
    )

    override val isConnected: Boolean
        get() = connected

    override val label: String = "Simulador TD-H3 v2 (H3_250317_SDR)"

    override suspend fun connect(): Result<Unit> {
        connected = true
        return Result.success(Unit)
    }

    override suspend fun disconnect() {
        connected = false
    }

    private fun rejectIfTx(cmd: Byte) {
        if (simulatedTxActive) {
            throw RadioRejectedException(cmd.toInt() and 0xFF)
        }
    }

    override suspend fun exchange(tx: ByteArray, expectedRxLen: Int, timeoutMs: Long): ByteArray {
        require(connected) { "Simulador desconectado" }
        require(tx.size == TdH3SdrProtocol.PACKET_LEN && tx[0] == TdH3SdrProtocol.MAGIC) {
            "Trama inválida para simulador"
        }

        val cmd = tx[1]
        tick++

        return when (cmd) {
            TdH3SdrProtocol.CMD_GET_STATUS -> {
                delay(2L)
                val rssiRaw = sampleRssiRaw(currentFreqHz)
                val noiseRaw = 18 + Random.nextInt(0, 12)
                registers[0x67] = rssiRaw
                registers[0x64] = noiseRaw
                val units10Hz = vfoRxFreqHz / 10L
                val bars = when {
                    rssiRaw >= 0x75 -> 4
                    rssiRaw >= 0x70 -> 3
                    rssiRaw >= 0x6B -> 2
                    else -> 1
                }
                val flags = (if (simulatedTxActive) 0x01 else 0x00) or 0x02
                byteArrayOf(
                    TdH3SdrProtocol.MAGIC,
                    TdH3SdrProtocol.CMD_GET_STATUS,
                    ((units10Hz ushr 24) and 0xFF).toByte(),
                    ((units10Hz ushr 16) and 0xFF).toByte(),
                    ((units10Hz ushr 8) and 0xFF).toByte(),
                    (units10Hz and 0xFF).toByte(),
                    ((rssiRaw ushr 8) and 0xFF).toByte(),
                    (rssiRaw and 0xFF).toByte(),
                    ((noiseRaw ushr 8) and 0xFF).toByte(),
                    (noiseRaw and 0xFF).toByte(),
                    bars.toByte(),
                    0x00,
                    flags.toByte()
                )
            }

            TdH3SdrProtocol.CMD_TUNE_AND_RSSI -> {
                rejectIfTx(cmd)
                delay(1L)
                val units10Hz = ((tx[2].toLong() and 0xFF) shl 24) or
                    ((tx[3].toLong() and 0xFF) shl 16) or
                    ((tx[4].toLong() and 0xFF) shl 8) or
                    (tx[5].toLong() and 0xFF)
                val freqHz = units10Hz * 10L
                currentFreqHz = freqHz
                registers[0x39] = ((units10Hz ushr 16) and 0xFFFF).toInt()
                registers[0x38] = (units10Hz and 0xFFFF).toInt()
                registers[0x30] = 0xBFF1

                val rssiRaw = sampleRssiRaw(freqHz)
                registers[0x67] = rssiRaw
                byteArrayOf(
                    TdH3SdrProtocol.MAGIC,
                    TdH3SdrProtocol.CMD_TUNE_AND_RSSI,
                    ((rssiRaw ushr 8) and 0xFF).toByte(),
                    (rssiRaw and 0xFF).toByte()
                )
            }

            TdH3SdrProtocol.CMD_SET_MOD -> {
                rejectIfTx(cmd)
                delay(2L)
                currentMod = Modulation.fromCode(tx[2].toInt() and 0xFF)
                if (currentMod == Modulation.AM) {
                    registers[0x43] = 0x0028
                    registers[0x47] = 0x6740
                    registers[0x13] = 0x03FF
                } else {
                    registers[0x43] = 0x3028
                    registers[0x47] = 0x6140
                    registers[0x13] = 0x03BE
                }
                byteArrayOf(TdH3SdrProtocol.MAGIC, TdH3SdrProtocol.CMD_SET_MOD, currentMod.code)
            }

            TdH3SdrProtocol.CMD_READ_BK_REG -> {
                delay(1L)
                val reg = tx[2].toInt() and 0x7F
                val value = if (reg == 0x67) sampleRssiRaw(currentFreqHz) else registers[reg]
                byteArrayOf(
                    TdH3SdrProtocol.MAGIC,
                    TdH3SdrProtocol.CMD_READ_BK_REG,
                    ((value ushr 8) and 0xFF).toByte(),
                    (value and 0xFF).toByte()
                )
            }

            TdH3SdrProtocol.CMD_WRITE_BK_REG -> {
                rejectIfTx(cmd)
                val reg = tx[2].toInt() and 0x7F
                val value = ((tx[3].toInt() and 0xFF) shl 8) or (tx[4].toInt() and 0xFF)
                if (!TdH3SdrProtocol.isSafeBkRegisterWrite(reg, value)) {
                    throw RadioRejectedException(cmd.toInt() and 0xFF)
                }
                registers[reg] = value
                byteArrayOf(TdH3SdrProtocol.MAGIC, TdH3SdrProtocol.CMD_WRITE_BK_REG, reg.toByte())
            }

            TdH3SdrProtocol.CMD_SWEEP_SET_START -> {
                rejectIfTx(cmd)
                val units10Hz = ((tx[2].toLong() and 0xFF) shl 24) or
                    ((tx[3].toLong() and 0xFF) shl 16) or
                    ((tx[4].toLong() and 0xFF) shl 8) or
                    (tx[5].toLong() and 0xFF)
                sweepStartHz = units10Hz * 10L
                byteArrayOf(TdH3SdrProtocol.MAGIC, TdH3SdrProtocol.CMD_SWEEP_SET_START, 0x00)
            }

            TdH3SdrProtocol.CMD_SWEEP_RUN -> {
                rejectIfTx(cmd)
                val step10Hz = ((tx[2].toLong() and 0xFF) shl 16) or
                    ((tx[3].toLong() and 0xFF) shl 8) or
                    (tx[4].toLong() and 0xFF)
                val count = tx[5].toInt() and 0xFF
                if (count == 0) throw RadioRejectedException(cmd.toInt() and 0xFF)
                delay(35L)
                val out = ByteArrayOutputStream(3 + count * 2)
                out.write(TdH3SdrProtocol.MAGIC.toInt())
                out.write(TdH3SdrProtocol.CMD_SWEEP_RUN.toInt())
                out.write(count)
                var f = sweepStartHz
                val stepHz = step10Hz * 10L
                for (i in 0 until count) {
                    val raw = if (simulatedTxActive) TdH3SdrProtocol.TX_ABORT_RSSI_SENTINEL else sampleRssiRaw(f)
                    out.write((raw ushr 8) and 0xFF)
                    out.write(raw and 0xFF)
                    f += stepHz
                }
                out.toByteArray()
            }

            TdH3SdrProtocol.CMD_SWEEP_RUN_8BIT -> {
                rejectIfTx(cmd)
                val step10Hz = ((tx[2].toLong() and 0xFF) shl 16) or
                    ((tx[3].toLong() and 0xFF) shl 8) or
                    (tx[4].toLong() and 0xFF)
                val count = tx[5].toInt() and 0xFF
                if (count == 0 || count > 96) throw RadioRejectedException(cmd.toInt() and 0xFF)
                delay(25L)
                val out = ByteArrayOutputStream(3 + count)
                out.write(TdH3SdrProtocol.MAGIC.toInt())
                out.write(TdH3SdrProtocol.CMD_SWEEP_RUN_8BIT.toInt())
                out.write(count)
                var f = sweepStartHz
                val stepHz = step10Hz * 10L
                for (i in 0 until count) {
                    val b = if (simulatedTxActive) {
                        TdH3SdrProtocol.TX_ABORT_RSSI_8BIT_SENTINEL
                    } else {
                        val raw = sampleRssiRaw(f)
                        if (raw >= 508) 254 else (raw ushr 1)
                    }
                    out.write(b)
                    f += stepHz
                }
                out.toByteArray()
            }

            TdH3SdrProtocol.CMD_RESTORE_RX -> {
                rejectIfTx(cmd)
                currentFreqHz = vfoRxFreqHz
                registers[0x30] = 0xBFF1
                byteArrayOf(TdH3SdrProtocol.MAGIC, TdH3SdrProtocol.CMD_RESTORE_RX, 0x00)
            }

            TdH3SdrProtocol.CMD_SET_VFO_FREQ -> {
                rejectIfTx(cmd)
                val units10Hz = ((tx[2].toLong() and 0xFF) shl 24) or
                    ((tx[3].toLong() and 0xFF) shl 16) or
                    ((tx[4].toLong() and 0xFF) shl 8) or
                    (tx[5].toLong() and 0xFF)
                vfoRxFreqHz = units10Hz * 10L
                currentFreqHz = vfoRxFreqHz
                val modByte = tx[6].toInt() and 0xFF
                if (modByte != 0xFF) {
                    currentMod = Modulation.fromCode(modByte)
                }
                registers[0x30] = 0xBFF1
                byteArrayOf(TdH3SdrProtocol.MAGIC, TdH3SdrProtocol.CMD_SET_VFO_FREQ, 0x00)
            }

            TdH3SdrProtocol.CMD_SET_AUDIO_MONITOR -> {
                rejectIfTx(cmd)
                val en = if ((tx[2].toInt() and 0xFF) != 0) 0x01.toByte() else 0x00.toByte()
                byteArrayOf(TdH3SdrProtocol.MAGIC, TdH3SdrProtocol.CMD_SET_AUDIO_MONITOR, en)
            }

            else -> error("Comando desconocido en simulador: $cmd")
        }
    }

    private fun sampleRssiRaw(freqHz: Long): Int {
        var dbm = -118f + (Random.nextFloat() * 4f - 2f)
        for (sig in signals) {
            val delta = abs(freqHz - sig.centerHz).toFloat()
            val sigma = sig.bwHz.toFloat()
            if (delta < sigma * 4f) {
                val fade = (sin(tick * 0.12 + sig.centerHz % 7) * 3.0).toFloat()
                val contrib = (sig.peakDbm + fade) - (-118f)
                val envelope = exp(-(delta * delta) / (2f * sigma * sigma))
                dbm = maxOf(dbm, -118f + contrib * envelope + (Random.nextFloat() * 1.5f))
            }
        }
        return ((dbm + 160f) * 2f).toInt().coerceIn(0, 0x1FF)
    }
}
