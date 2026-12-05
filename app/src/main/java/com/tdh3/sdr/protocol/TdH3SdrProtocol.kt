package com.tdh3.sdr.protocol

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Protocolo binario SDR v2 de 7 bytes (0x53 'S') para H3_250317_SDR.BIN a 38400 bps, 8N1.
 */
object TdH3SdrProtocol {
    const val MAGIC: Byte = 0x53 // 'S'
    const val ERR_REJECTED: Byte = 0xEE.toByte()
    const val PACKET_LEN = 7

    const val CMD_GET_STATUS: Byte = 0x01
    const val CMD_TUNE_AND_RSSI: Byte = 0x02
    const val CMD_SET_MOD: Byte = 0x03
    const val CMD_READ_BK_REG: Byte = 0x04
    const val CMD_WRITE_BK_REG: Byte = 0x05
    const val CMD_SWEEP_SET_START: Byte = 0x06
    const val CMD_SWEEP_RUN: Byte = 0x07
    const val CMD_RESTORE_RX: Byte = 0x08
    const val CMD_SET_VFO_FREQ: Byte = 0x09
    const val CMD_SET_AUDIO_MONITOR: Byte = 0x0A
    const val CMD_SWEEP_RUN_8BIT: Byte = 0x0B

    const val RESP_LEN_GET_STATUS = 13
    const val RESP_LEN_TUNE_AND_RSSI = 4
    const val RESP_LEN_SET_MOD = 3
    const val RESP_LEN_READ_BK_REG = 4
    const val RESP_LEN_WRITE_BK_REG = 3
    const val RESP_LEN_SWEEP_SET_START = 3
    const val RESP_LEN_RESTORE_RX = 3
    const val RESP_LEN_SET_VFO_FREQ = 3
    const val RESP_LEN_SET_AUDIO_MONITOR = 3

    const val TX_ABORT_RSSI_SENTINEL = 0xFFFF
    const val TX_ABORT_RSSI_8BIT_SENTINEL = 0xFF
    const val BK_REG_CONTROL = 0x30
    const val BK_REG_PA_BIAS = 0x36
    const val BK_REG30_TX_PA_MASK = 0x400E

    fun isSafeBkRegisterWrite(reg: Int, value: Int): Boolean {
        val r = reg and 0x7F
        if (r == BK_REG_PA_BIAS) return false
        if (r == BK_REG_CONTROL && (value and BK_REG30_TX_PA_MASK) != 0) return false
        return true
    }

    fun buildGetStatus(): ByteArray = byteArrayOf(
        MAGIC, CMD_GET_STATUS, 0x00, 0x00, 0x00, 0x00, 0x00
    )

    fun parseGetStatus(rx: ByteArray): RadioStatus {
        checkNotRejected(rx)
        require(rx.size >= RESP_LEN_GET_STATUS) { "GET_STATUS inválido: len=${rx.size}" }
        require(rx[0] == MAGIC && rx[1] == CMD_GET_STATUS) { "Cabecera GET_STATUS inválida" }

        val freq10Hz = ((rx[2].toLong() and 0xFF) shl 24) or
            ((rx[3].toLong() and 0xFF) shl 16) or
            ((rx[4].toLong() and 0xFF) shl 8) or
            (rx[5].toLong() and 0xFF)

        val rssiRaw = ((rx[6].toInt() and 0xFF) shl 8) or (rx[7].toInt() and 0xFF)
        val noiseRaw = ((rx[8].toInt() and 0xFF) shl 8) or (rx[9].toInt() and 0xFF)
        val sMeter = rx[10].toInt() and 0xFF
        val rawMode = rx[11].toInt() and 0xFF
        val sysMode = SysMode.fromByte(rawMode)
        val activeMod = if (rawMode in 0..2) Modulation.fromCode(rawMode) else null
        val flags = rx[12].toInt() and 0xFF

        return RadioStatus(
            freqHz = freq10Hz * 10L,
            rssiRaw = rssiRaw,
            rssiDbm = rssiRawToDbm(rssiRaw),
            noiseRaw = noiseRaw,
            sMeterBars = sMeter,
            sysMode = sysMode,
            txActive = (flags and 0x01) != 0,
            rxAwake = (flags and 0x02) != 0,
            monitorOpen = (flags and 0x04) != 0,
            activeModulation = activeMod
        )
    }

    fun buildTuneAndRssi(freqHz: Long, settleDelay: Int = 4): ByteArray {
        val units10Hz = (freqHz / 10L).coerceIn(0L, 0xFFFFFFFFL)
        return byteArrayOf(
            MAGIC,
            CMD_TUNE_AND_RSSI,
            ((units10Hz ushr 24) and 0xFF).toByte(),
            ((units10Hz ushr 16) and 0xFF).toByte(),
            ((units10Hz ushr 8) and 0xFF).toByte(),
            (units10Hz and 0xFF).toByte(),
            settleDelay.coerceIn(0, 255).toByte()
        )
    }

    fun parseTuneAndRssi(rx: ByteArray): Int {
        checkNotRejected(rx)
        require(rx.size >= RESP_LEN_TUNE_AND_RSSI) { "TUNE_AND_RSSI inválido: len=${rx.size}" }
        require(rx[0] == MAGIC && rx[1] == CMD_TUNE_AND_RSSI) { "Cabecera TUNE_AND_RSSI inválida" }
        return ((rx[2].toInt() and 0xFF) shl 8) or (rx[3].toInt() and 0xFF)
    }

    fun buildSetMod(modulation: Modulation): ByteArray = byteArrayOf(
        MAGIC, CMD_SET_MOD, modulation.code, 0x00, 0x00, 0x00, 0x00
    )

    fun parseSetMod(rx: ByteArray): Modulation {
        checkNotRejected(rx)
        require(rx.size >= RESP_LEN_SET_MOD) { "SET_MOD inválido: len=${rx.size}" }
        require(rx[0] == MAGIC && rx[1] == CMD_SET_MOD) { "Cabecera SET_MOD inválida" }
        return Modulation.fromCode(rx[2].toInt() and 0xFF)
    }

    fun buildReadBkReg(reg: Int): ByteArray = byteArrayOf(
        MAGIC, CMD_READ_BK_REG, (reg and 0x7F).toByte(), 0x00, 0x00, 0x00, 0x00
    )

    fun parseReadBkReg(rx: ByteArray): Int {
        checkNotRejected(rx)
        require(rx.size >= RESP_LEN_READ_BK_REG) { "READ_BK_REG inválido: len=${rx.size}" }
        require(rx[0] == MAGIC && rx[1] == CMD_READ_BK_REG) { "Cabecera READ_BK_REG inválida" }
        return ((rx[2].toInt() and 0xFF) shl 8) or (rx[3].toInt() and 0xFF)
    }

    fun buildWriteBkReg(reg: Int, value: Int): ByteArray {
        require(isSafeBkRegisterWrite(reg, value)) {
            "Escritura bloqueada por seguridad RF (Reg 0x${reg.toString(16).uppercase()}=0x${value.toString(16).uppercase()})"
        }
        return byteArrayOf(
            MAGIC,
            CMD_WRITE_BK_REG,
            (reg and 0x7F).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte(),
            0x00,
            0x00
        )
    }

    fun parseWriteBkReg(rx: ByteArray): Int {
        checkNotRejected(rx)
        require(rx.size >= RESP_LEN_WRITE_BK_REG) { "WRITE_BK_REG inválido: len=${rx.size}" }
        require(rx[0] == MAGIC && rx[1] == CMD_WRITE_BK_REG) { "Cabecera WRITE_BK_REG inválida" }
        return rx[2].toInt() and 0xFF
    }

    fun buildSweepSetStart(startFreqHz: Long, settleDelay: Int = 4): ByteArray {
        val units10Hz = (startFreqHz / 10L).coerceIn(0L, 0xFFFFFFFFL)
        return byteArrayOf(
            MAGIC,
            CMD_SWEEP_SET_START,
            ((units10Hz ushr 24) and 0xFF).toByte(),
            ((units10Hz ushr 16) and 0xFF).toByte(),
            ((units10Hz ushr 8) and 0xFF).toByte(),
            (units10Hz and 0xFF).toByte(),
            settleDelay.coerceIn(0, 255).toByte()
        )
    }

    fun buildSweepRun(stepHz: Long, count: Int): ByteArray {
        val step10Hz = (stepHz / 10L).coerceIn(1L, 0xFFFFFFL)
        val c = count.coerceIn(1, 128)
        return byteArrayOf(
            MAGIC,
            CMD_SWEEP_RUN,
            ((step10Hz ushr 16) and 0xFF).toByte(),
            ((step10Hz ushr 8) and 0xFF).toByte(),
            (step10Hz and 0xFF).toByte(),
            c.toByte(),
            0x00
        )
    }

    fun parseSweepBatch(rx: ByteArray): Pair<IntArray, Boolean> {
        checkNotRejected(rx)
        require(rx.size >= 3 && rx[0] == MAGIC && rx[1] == CMD_SWEEP_RUN) {
            "Cabecera SWEEP_RUN inválida"
        }
        val count = rx[2].toInt() and 0xFF
        require(rx.size >= 3 + count * 2) {
            "Payload SWEEP_RUN incompleto: esperado ${3 + count * 2}, recibido ${rx.size}"
        }
        val rssiRaw = IntArray(count)
        var abortedByTx = false
        for (i in 0 until count) {
            val idx = 3 + i * 2
            val raw = ((rx[idx].toInt() and 0xFF) shl 8) or (rx[idx + 1].toInt() and 0xFF)
            if (raw == TX_ABORT_RSSI_SENTINEL) {
                abortedByTx = true
                rssiRaw[i] = 0
            } else {
                rssiRaw[i] = raw
            }
        }
        return rssiRaw to abortedByTx
    }

    fun buildSweepRun8Bit(stepHz: Long, count: Int): ByteArray {
        val step10Hz = (stepHz / 10L).coerceIn(1L, 0xFFFFFFL)
        val c = count.coerceIn(1, 96)
        return byteArrayOf(
            MAGIC,
            CMD_SWEEP_RUN_8BIT,
            ((step10Hz ushr 16) and 0xFF).toByte(),
            ((step10Hz ushr 8) and 0xFF).toByte(),
            (step10Hz and 0xFF).toByte(),
            c.toByte(),
            0x00
        )
    }

    fun parseSweepBatch8Bit(rx: ByteArray): Pair<IntArray, Boolean> {
        checkNotRejected(rx)
        require(rx.size >= 3 && rx[0] == MAGIC && rx[1] == CMD_SWEEP_RUN_8BIT) {
            "Cabecera SWEEP_RUN_8BIT inválida"
        }
        val count = rx[2].toInt() and 0xFF
        require(rx.size >= 3 + count) {
            "Payload SWEEP_RUN_8BIT incompleto: esperado ${3 + count}, recibido ${rx.size}"
        }
        val rssiRaw = IntArray(count)
        var abortedByTx = false
        for (i in 0 until count) {
            val b = rx[3 + i].toInt() and 0xFF
            if (b == TX_ABORT_RSSI_8BIT_SENTINEL) {
                abortedByTx = true
                rssiRaw[i] = 0
            } else {
                rssiRaw[i] = b shl 1
            }
        }
        return rssiRaw to abortedByTx
    }

    fun buildRestoreRx(): ByteArray = byteArrayOf(
        MAGIC, CMD_RESTORE_RX, 0x00, 0x00, 0x00, 0x00, 0x00
    )

    fun buildSetVfoFreq(freqHz: Long, modulation: Modulation? = null): ByteArray {
        val units10Hz = (freqHz / 10L).coerceIn(0L, 0xFFFFFFFFL)
        val modByte = modulation?.code ?: 0xFF.toByte()
        return byteArrayOf(
            MAGIC,
            CMD_SET_VFO_FREQ,
            ((units10Hz ushr 24) and 0xFF).toByte(),
            ((units10Hz ushr 16) and 0xFF).toByte(),
            ((units10Hz ushr 8) and 0xFF).toByte(),
            (units10Hz and 0xFF).toByte(),
            modByte
        )
    }

    fun buildSetAudioMonitor(enabled: Boolean): ByteArray = byteArrayOf(
        MAGIC,
        CMD_SET_AUDIO_MONITOR,
        if (enabled) 0x01 else 0x00,
        0x00,
        0x00,
        0x00,
        0x00
    )

    fun parseAudioMonitor(rx: ByteArray): Boolean {
        checkNotRejected(rx)
        require(rx.size >= RESP_LEN_SET_AUDIO_MONITOR && rx[0] == MAGIC && rx[1] == CMD_SET_AUDIO_MONITOR) {
            "Cabecera SET_AUDIO_MONITOR inválida"
        }
        return (rx[2].toInt() and 0xFF) != 0
    }

    fun parseSimpleAck(rx: ByteArray, expectedCmd: Byte) {
        checkNotRejected(rx)
        require(rx.size >= 3 && rx[0] == MAGIC && rx[1] == expectedCmd) {
            "ACK inválido para comando 0x${expectedCmd.toInt().and(0xFF).toString(16)}"
        }
    }

    fun checkNotRejected(rx: ByteArray) {
        if (rx.size >= 3 && rx[0] == MAGIC && rx[1] == ERR_REJECTED) {
            throw RadioRejectedException(rx[2].toInt() and 0xFF)
        }
    }

    /**
     * Busca la primera cabecera válida [0x53, expectedCmd] o [0x53, 0xEE] dentro de un buffer
     * que pueda contener bytes basura previos, y devuelve la trama alineada si está completa.
     */
    fun extractAlignedFrame(rawStream: ByteArray, expectedCmd: Byte, expectedLen: Int): ByteArray? {
        for (i in 0 until rawStream.size - 1) {
            if (rawStream[i] == MAGIC) {
                val cmd = rawStream[i + 1]
                if (cmd == ERR_REJECTED) {
                    if (i + 3 <= rawStream.size) {
                        return rawStream.copyOfRange(i, i + 3)
                    }
                    return null
                }
                if (cmd == expectedCmd) {
                    if (i + expectedLen <= rawStream.size) {
                        return rawStream.copyOfRange(i, i + expectedLen)
                    }
                    return null
                }
            }
        }
        return null
    }

    fun computeSweepBins(spanHz: Long, stepHz: Long): Int {
        val safeStep = stepHz.coerceAtLeast(1_000L)
        return ((spanHz / safeStep).toInt() + 1).coerceIn(16, 128)
    }

    fun rssiRawToDbm(raw: Int): Float = ((raw and 0x1FF) / 2.0f) - 160.0f

    fun dbmToSUnit(dbm: Float): String {
        val s = ((dbm + 127f) / 6f).roundToInt()
        return when {
            s <= 0 -> "S0"
            s <= 9 -> "S$s"
            else -> {
                val over = (dbm - (-73f)).roundToInt().coerceIn(5, 60)
                "S9+$over"
            }
        }
    }

    fun formatFreqMhz(freqHz: Long): String {
        val mhz = freqHz / 1_000_000.0
        return String.format(Locale.US, "%.5f MHz", mhz)
    }

    fun toHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
}
