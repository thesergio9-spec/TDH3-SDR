package com.tdh3.sdr.protocol

import java.io.IOException

enum class Modulation(val code: Byte, val label: String) {
    FM(0x00, "FM"),
    AM(0x01, "AM"),
    USB(0x02, "USB");

    companion object {
        fun fromCode(code: Int): Modulation = when (code) {
            1 -> AM
            2 -> USB
            else -> FM
        }
    }
}

enum class SysMode(val label: String) {
    HAM("HAM"),
    GMRS("GMRS"),
    UNLOCK("UNLOCK");

    companion object {
        fun fromByte(raw: Int): SysMode = when {
            (raw and 0x10) != 0 -> UNLOCK
            (raw and 0x08) != 0 -> GMRS
            else -> HAM
        }
    }
}

enum class ConnectionState(val label: String) {
    DISCONNECTED("Desconectado"),
    CONNECTING("Conectando..."),
    CONNECTED_USB("USB-C Conectado"),
    CONNECTED_BLE("Bluetooth BLE"),
    CONNECTED_SIM("Simulador RF")
}

data class BleDeviceItem(
    val name: String,
    val address: String,
    val rssi: Int,
    val isLikelyTdH3: Boolean
)

class RadioRejectedException(
    val rejectedCmd: Int,
    message: String = "Comando 0x${rejectedCmd.toString(16).uppercase()} rechazado por seguridad (TX activo o registro protegido)"
) : IOException(message)

data class RadioStatus(
    val freqHz: Long,
    val rssiRaw: Int,
    val rssiDbm: Float,
    val noiseRaw: Int,
    val sMeterBars: Int,
    val sysMode: SysMode,
    val txActive: Boolean = false,
    val rxAwake: Boolean = true,
    val monitorOpen: Boolean = false,
    val activeModulation: Modulation? = null
)

data class SpectrumFrame(
    val startHz: Long,
    val stopHz: Long,
    val stepHz: Long,
    val binsDbm: FloatArray,
    val peakFreqHz: Long,
    val peakDbm: Float,
    val abortedByTx: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SpectrumFrame) return false
        return startHz == other.startHz &&
            stopHz == other.stopHz &&
            stepHz == other.stepHz &&
            binsDbm.contentEquals(other.binsDbm) &&
            peakFreqHz == other.peakFreqHz &&
            peakDbm == other.peakDbm &&
            abortedByTx == other.abortedByTx
    }

    override fun hashCode(): Int {
        var result = startHz.hashCode()
        result = 31 * result + stopHz.hashCode()
        result = 31 * result + stepHz.hashCode()
        result = 31 * result + binsDbm.contentHashCode()
        result = 31 * result + peakFreqHz.hashCode()
        result = 31 * result + peakDbm.hashCode()
        result = 31 * result + abortedByTx.hashCode()
        return result
    }
}

data class BandPreset(
    val name: String,
    val centerHz: Long,
    val spanHz: Long,
    val stepHz: Long,
    val modulation: Modulation,
    val txAllowed: Boolean = false
)

data class SavedChannel(
    val id: Long,
    val name: String,
    val freqHz: Long,
    val modulation: Modulation,
    val notes: String = ""
)

data class RegisterEntry(
    val reg: Int,
    val name: String,
    val value: Int? = null,
    val description: String = ""
)

data class SerialLogEntry(
    val timestampMs: Long,
    val direction: String,
    val hex: String
)

val DEFAULT_BAND_PRESETS = listOf(
    BandPreset("HF 17m (RX)", 18_100_000L, 400_000L, 12_500L, Modulation.AM, txAllowed = false),
    BandPreset("CB 11m (RX)", 27_185_000L, 1_000_000L, 10_000L, Modulation.AM, txAllowed = false),
    BandPreset("Aérea AM", 121_500_000L, 2_000_000L, 25_000L, Modulation.AM, txAllowed = false),
    BandPreset("VHF 2m HAM", 146_000_000L, 2_000_000L, 25_000L, Modulation.FM, txAllowed = true),
    BandPreset("VHF Com.", 162_400_000L, 2_000_000L, 25_000L, Modulation.FM, txAllowed = false),
    BandPreset("SATCOM (RX)", 255_550_000L, 2_000_000L, 25_000L, Modulation.FM, txAllowed = false),
    BandPreset("UHF 70cm", 435_000_000L, 2_000_000L, 25_000L, Modulation.FM, txAllowed = true),
    BandPreset("GMRS / PMR", 462_625_000L, 1_000_000L, 12_500L, Modulation.FM, txAllowed = true)
)

val KEY_BK4819_REGISTERS = listOf(
    RegisterEntry(0x30, "Control Principal", description = "VCO / PLL / RX (bits TX bloqueados)"),
    RegisterEntry(0x37, "Alimentación RF", description = "0x1F0F RX activo / ahorro energía"),
    RegisterEntry(0x38, "Frec. Low (16b)", description = "16 bits bajos de frecuencia (10 Hz/LSB)"),
    RegisterEntry(0x39, "Frec. High (16b)", description = "16 bits altos de frecuencia (10 Hz/LSB)"),
    RegisterEntry(0x43, "Ancho de Banda IF", description = "Filtro IF Wide/Narrow/AM"),
    RegisterEntry(0x47, "Control AF / Mod", description = "0x6140 FM / 0x6740 AM"),
    RegisterEntry(0x13, "Ganancia / AGC", description = "Configuración AGC / RX"),
    RegisterEntry(0x64, "Ruido / Glitch", description = "Indicador de ruido de demodulador"),
    RegisterEntry(0x67, "RSSI (9-bit)", description = "Nivel de señal recibida en vivo")
)
