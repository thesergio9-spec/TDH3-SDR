package com.tdh3.sdr.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tdh3.sdr.data.ChannelStore
import com.tdh3.sdr.protocol.BandPreset
import com.tdh3.sdr.protocol.BleDeviceItem
import com.tdh3.sdr.protocol.BleGattTransport
import com.tdh3.sdr.protocol.ConnectionState
import com.tdh3.sdr.protocol.KEY_BK4819_REGISTERS
import com.tdh3.sdr.protocol.Modulation
import com.tdh3.sdr.protocol.RadioRejectedException
import com.tdh3.sdr.protocol.RadioStatus
import com.tdh3.sdr.protocol.RadioTransport
import com.tdh3.sdr.protocol.RegisterEntry
import com.tdh3.sdr.protocol.SavedChannel
import com.tdh3.sdr.protocol.SerialLogEntry
import com.tdh3.sdr.protocol.SimulatorTransport
import com.tdh3.sdr.protocol.SpectrumFrame
import com.tdh3.sdr.protocol.SysMode
import com.tdh3.sdr.protocol.TdH3SdrProtocol
import com.tdh3.sdr.protocol.UsbSerialTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class SdrUiState(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val transportLabel: String = "Sin conexión",
    val errorMessage: String? = null,
    val txBlockedWarning: Boolean = false,
    val tunedFreqHz: Long = 146_520_000L,
    val centerFreqHz: Long = 146_000_000L,
    val spanHz: Long = 2_000_000L,
    val stepHz: Long = 25_000L,
    val settleDelay: Int = 200,
    val modulation: Modulation = Modulation.FM,
    val isSweeping: Boolean = true,
    val audioMonitorEnabled: Boolean = false,
    val peakHoldEnabled: Boolean = true,
    val squelchDbm: Float = -102f,
    val verboseLog: Boolean = false,
    val liveStatus: RadioStatus = RadioStatus(
        freqHz = 146_520_000L,
        rssiRaw = 0,
        rssiDbm = -120f,
        noiseRaw = 0,
        sMeterBars = 0,
        sysMode = SysMode.HAM
    ),
    val spectrum: SpectrumFrame? = null,
    val peakHoldDbm: FloatArray? = null,
    val waterfall: List<FloatArray> = emptyList(),
    val sweepsPerSec: Float = 0f,
    val savedChannels: List<SavedChannel> = emptyList(),
    val registers: List<RegisterEntry> = KEY_BK4819_REGISTERS,
    val serialLog: List<SerialLogEntry> = emptyList(),
    val isScanningBle: Boolean = false,
    val bleDevices: List<BleDeviceItem> = emptyList(),
    val savedBleLabel: String? = null
) {
    val binCount: Int
        get() {
            val base = TdH3SdrProtocol.computeSweepBins(spanHz, stepHz)
            return if (connectionState == ConnectionState.CONNECTED_BLE) base.coerceAtMost(48) else base
        }
}

class SdrViewModel(application: Application) : AndroidViewModel(application) {

    private val channelStore = ChannelStore(application.applicationContext)
    private val usbTransport = UsbSerialTransport(application.applicationContext)
    private val bleTransport = BleGattTransport(application.applicationContext)
    private val simTransport = SimulatorTransport()
    private var activeTransport: RadioTransport? = null
    private var workerJob: Job? = null
    private val pendingCommands = Channel<suspend (RadioTransport) -> Unit>(capacity = Channel.UNLIMITED)
    @Volatile
    private var useFast8BitSweep = true
    @Volatile
    private var lastUserTuneMs = 0L

    private val _uiState = MutableStateFlow(
        SdrUiState(
            savedChannels = channelStore.load(),
            savedBleLabel = if (bleTransport.hasSavedDevice) bleTransport.label else null
        )
    )
    val uiState: StateFlow<SdrUiState> = _uiState.asStateFlow()

    private val maxWaterfallRows = 96
    private val maxConsecutiveErrors = 3
    private var nextChannelId = (_uiState.value.savedChannels.maxOfOrNull { it.id } ?: 100L) + 1L

    fun connectUsb() {
        connectWith(usbTransport, ConnectionState.CONNECTED_USB)
    }

    fun connectSimulator() {
        connectWith(simTransport, ConnectionState.CONNECTED_SIM)
    }

    fun startBleScan() {
        _uiState.update { it.copy(bleDevices = emptyList(), isScanningBle = true, errorMessage = null) }
        val res = bleTransport.startScan { dev ->
            _uiState.update { state ->
                val filtered = state.bleDevices.filterNot { it.address == dev.address }
                val sorted = (filtered + dev).sortedWith(
                    compareByDescending<BleDeviceItem> { it.isLikelyTdH3 }.thenByDescending { it.rssi }
                )
                state.copy(bleDevices = sorted)
            }
        }
        if (res.isFailure) {
            _uiState.update {
                it.copy(
                    isScanningBle = false,
                    errorMessage = res.exceptionOrNull()?.message ?: "Error iniciando escaneo BLE"
                )
            }
        }
    }

    fun stopBleScan() {
        bleTransport.stopScan()
        _uiState.update { it.copy(isScanningBle = false) }
    }

    fun connectBle(device: BleDeviceItem) {
        stopBleScan()
        bleTransport.setTargetDevice(device.address, device.name)
        _uiState.update { it.copy(savedBleLabel = bleTransport.label) }
        connectWith(bleTransport, ConnectionState.CONNECTED_BLE)
    }

    fun connectLastBle() {
        if (!bleTransport.hasSavedDevice) return
        stopBleScan()
        connectWith(bleTransport, ConnectionState.CONNECTED_BLE)
    }

    private fun enqueueCommand(action: suspend (RadioTransport) -> Unit) {
        if (activeTransport == null) return
        pendingCommands.trySend(action)
    }

    private fun drainPendingCommands() {
        while (pendingCommands.tryReceive().isSuccess) {
            // drop stale commands on reconnect/disconnect
        }
    }

    private fun connectWith(transport: RadioTransport, targetState: ConnectionState) {
        viewModelScope.launch {
            stopWorker()
            drainPendingCommands()
            useFast8BitSweep = true
            activeTransport?.disconnect()
            _uiState.update {
                it.copy(
                    connectionState = ConnectionState.CONNECTING,
                    errorMessage = null,
                    txBlockedWarning = false
                )
            }
            val result = transport.connect()
            if (result.isSuccess) {
                activeTransport = transport
                _uiState.update {
                    it.copy(
                        connectionState = targetState,
                        transportLabel = transport.label,
                        errorMessage = null
                    )
                }
                startWorker()
                if (targetState != ConnectionState.CONNECTED_BLE) {
                    refreshKeyRegisters()
                }
            } else {
                activeTransport = null
                _uiState.update {
                    it.copy(
                        connectionState = ConnectionState.DISCONNECTED,
                        transportLabel = "Sin conexión",
                        errorMessage = result.exceptionOrNull()?.message ?: "Error al conectar"
                    )
                }
            }
        }
    }

    fun disconnect() {
        viewModelScope.launch(Dispatchers.IO) {
            stopWorker()
            val transport = activeTransport
            activeTransport = null
            if (transport != null && transport.isConnected) {
                // Restaurar VFO RX solo si no hay contención (timeout corto)
                runCatching {
                    val tx = TdH3SdrProtocol.buildRestoreRx()
                    transport.exchange(tx, TdH3SdrProtocol.RESP_LEN_RESTORE_RX, timeoutMs = 250L)
                }
                transport.disconnect()
            }
            _uiState.update {
                it.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    transportLabel = "Sin conexión",
                    txBlockedWarning = false,
                    sweepsPerSec = 0f
                )
            }
        }
    }

    fun onUsbDetached() {
        if (_uiState.value.connectionState == ConnectionState.CONNECTED_USB) {
            viewModelScope.launch {
                stopWorker()
                val t = activeTransport
                activeTransport = null
                t?.disconnect()
                _uiState.update {
                    it.copy(
                        connectionState = ConnectionState.DISCONNECTED,
                        transportLabel = "USB-C desconectado",
                        txBlockedWarning = false,
                        sweepsPerSec = 0f
                    )
                }
            }
        }
    }

    fun onAppBackgrounded() {
        if (_uiState.value.isSweeping && activeTransport?.isConnected == true) {
            _uiState.update { it.copy(isSweeping = false, sweepsPerSec = 0f) }
            restoreFactoryRx()
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun toggleSweep() {
        val next = !_uiState.value.isSweeping
        _uiState.update { it.copy(isSweeping = next, sweepsPerSec = if (next) it.sweepsPerSec else 0f) }
        if (!next) {
            // Al pasar a Escuchar, sintonizar el VFO real de la radio (y pantalla LCD) en la frecuencia elegida
            applyVfoFreqNow(_uiState.value.tunedFreqHz, _uiState.value.modulation)
        }
    }

    fun toggleAudioMonitor() {
        val state = _uiState.value
        val next = !state.audioMonitorEnabled
        val wasSweeping = state.isSweeping
        _uiState.update {
            it.copy(
                audioMonitorEnabled = next,
                isSweeping = if (next) false else it.isSweeping,
                sweepsPerSec = if (next) 0f else it.sweepsPerSec
            )
        }
        if (next && wasSweeping) {
            applyVfoFreqNow(state.tunedFreqHz, state.modulation)
        }
        enqueueCommand { transport ->
            val tx = TdH3SdrProtocol.buildSetAudioMonitor(next)
            val rx = transport.exchange(tx, TdH3SdrProtocol.RESP_LEN_SET_AUDIO_MONITOR)
            logFrame("TX", tx, force = true)
            logFrame("RX", rx, force = true)
            val confirmed = TdH3SdrProtocol.parseAudioMonitor(rx)
            _uiState.update { it.copy(audioMonitorEnabled = confirmed, txBlockedWarning = false) }
        }
    }

    fun restoreFactoryRx() {
        enqueueCommand { transport ->
            val tx = TdH3SdrProtocol.buildRestoreRx()
            val rx = transport.exchange(tx, TdH3SdrProtocol.RESP_LEN_RESTORE_RX)
            logFrame("TX", tx, force = true)
            logFrame("RX", rx, force = true)
            TdH3SdrProtocol.parseSimpleAck(rx, TdH3SdrProtocol.CMD_RESTORE_RX)
            _uiState.update { it.copy(txBlockedWarning = false) }
        }
    }

    fun togglePeakHold() {
        _uiState.update { state ->
            val next = !state.peakHoldEnabled
            state.copy(
                peakHoldEnabled = next,
                peakHoldDbm = if (next) state.spectrum?.binsDbm?.copyOf() else null
            )
        }
    }

    fun clearPeakHold() {
        _uiState.update { it.copy(peakHoldDbm = null) }
    }

    fun toggleVerboseLog() {
        _uiState.update { it.copy(verboseLog = !it.verboseLog) }
    }

    fun setFrequency(freqHz: Long, recenterIfOutside: Boolean = true) {
        val clamped = freqHz.coerceIn(18_000_000L, 1_300_000_000L)
        lastUserTuneMs = System.currentTimeMillis()
        _uiState.update { state ->
            val halfSpan = state.spanHz / 2L
            val outside = clamped < (state.centerFreqHz - halfSpan) || clamped > (state.centerFreqHz + halfSpan)
            state.copy(
                tunedFreqHz = clamped,
                centerFreqHz = if (recenterIfOutside && outside) clamped else state.centerFreqHz
            )
        }
        if (!_uiState.value.isSweeping || recenterIfOutside) {
            applyVfoFreqNow(clamped, _uiState.value.modulation)
        }
    }

    fun stepFrequency(direction: Int) {
        val state = _uiState.value
        setFrequency(state.tunedFreqHz + direction * state.stepHz)
    }

    fun setSpan(spanHz: Long) {
        _uiState.update {
            it.copy(
                spanHz = spanHz.coerceIn(200_000L, 20_000_000L),
                peakHoldDbm = null,
                waterfall = emptyList()
            )
        }
    }

    fun setStep(stepHz: Long) {
        _uiState.update {
            it.copy(
                stepHz = stepHz.coerceIn(2_500L, 100_000L),
                peakHoldDbm = null,
                waterfall = emptyList()
            )
        }
    }

    fun setSquelchDbm(dbm: Float) {
        _uiState.update { it.copy(squelchDbm = dbm.coerceIn(-130f, -45f)) }
    }

    fun setSettleDelay(delayCycles: Int) {
        _uiState.update { it.copy(settleDelay = delayCycles.coerceIn(20, 255)) }
    }

    fun setModulation(modulation: Modulation) {
        _uiState.update { it.copy(modulation = modulation) }
        enqueueCommand { transport ->
            val tx = TdH3SdrProtocol.buildSetMod(modulation)
            val rx = transport.exchange(tx, TdH3SdrProtocol.RESP_LEN_SET_MOD)
            logFrame("TX", tx, force = true)
            logFrame("RX", rx, force = true)
            val confirmed = TdH3SdrProtocol.parseSetMod(rx)
            _uiState.update { it.copy(modulation = confirmed, txBlockedWarning = false) }
        }
    }

    fun selectBandPreset(preset: BandPreset) {
        lastUserTuneMs = System.currentTimeMillis()
        _uiState.update {
            it.copy(
                centerFreqHz = preset.centerHz,
                tunedFreqHz = preset.centerHz,
                spanHz = preset.spanHz,
                stepHz = preset.stepHz,
                modulation = preset.modulation,
                peakHoldDbm = null,
                waterfall = emptyList()
            )
        }
        applyVfoFreqNow(preset.centerHz, preset.modulation)
    }

    fun saveCurrentChannel(name: String, notes: String) {
        val state = _uiState.value
        val cleanName = name.trim().ifEmpty { TdH3SdrProtocol.formatFreqMhz(state.tunedFreqHz) }
        val newCh = SavedChannel(
            id = nextChannelId++,
            name = cleanName,
            freqHz = state.tunedFreqHz,
            modulation = state.modulation,
            notes = notes.trim()
        )
        val updated = listOf(newCh) + state.savedChannels
        channelStore.save(updated)
        _uiState.update { it.copy(savedChannels = updated) }
    }

    fun tuneChannel(channel: SavedChannel) {
        _uiState.update {
            it.copy(
                centerFreqHz = channel.freqHz,
                tunedFreqHz = channel.freqHz,
                modulation = channel.modulation,
                isSweeping = false,
                sweepsPerSec = 0f,
                peakHoldDbm = null,
                waterfall = emptyList()
            )
        }
        applyVfoFreqNow(channel.freqHz, channel.modulation)
    }

    fun deleteChannel(id: Long) {
        val updated = _uiState.value.savedChannels.filterNot { ch -> ch.id == id }
        channelStore.save(updated)
        _uiState.update { it.copy(savedChannels = updated) }
    }

    fun readBkRegister(reg: Int) {
        val transport = activeTransport ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val tx = TdH3SdrProtocol.buildReadBkReg(reg)
                val rx = transport.exchange(tx, TdH3SdrProtocol.RESP_LEN_READ_BK_REG)
                logFrame("TX", tx, force = true)
                logFrame("RX", rx, force = true)
                val value = TdH3SdrProtocol.parseReadBkReg(rx)
                updateRegisterValue(reg, value)
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
            }
        }
    }

    fun writeBkRegister(reg: Int, value: Int) {
        if (!TdH3SdrProtocol.isSafeBkRegisterWrite(reg, value)) {
            _uiState.update {
                it.copy(errorMessage = "Escritura bloqueada: Reg 0x36 y bits TX/PA en Reg 0x30 están protegidos.")
            }
            return
        }
        val transport = activeTransport ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val tx = TdH3SdrProtocol.buildWriteBkReg(reg, value)
                val rx = transport.exchange(tx, TdH3SdrProtocol.RESP_LEN_WRITE_BK_REG)
                logFrame("TX", tx, force = true)
                logFrame("RX", rx, force = true)
                TdH3SdrProtocol.parseWriteBkReg(rx)
                readBkRegister(reg)
            }.onFailure { err ->
                if (err is RadioRejectedException) {
                    _uiState.update { it.copy(txBlockedWarning = true, errorMessage = err.message) }
                } else {
                    _uiState.update { it.copy(errorMessage = err.message) }
                }
            }
        }
    }

    fun refreshKeyRegisters() {
        val transport = activeTransport ?: return
        viewModelScope.launch(Dispatchers.IO) {
            for (entry in KEY_BK4819_REGISTERS) {
                runCatching {
                    val tx = TdH3SdrProtocol.buildReadBkReg(entry.reg)
                    val rx = transport.exchange(tx, TdH3SdrProtocol.RESP_LEN_READ_BK_REG)
                    val value = TdH3SdrProtocol.parseReadBkReg(rx)
                    updateRegisterValue(entry.reg, value)
                }
            }
        }
    }

    fun clearSerialLog() {
        _uiState.update { it.copy(serialLog = emptyList()) }
    }

    private fun updateRegisterValue(reg: Int, value: Int) {
        _uiState.update { state ->
            val exists = state.registers.any { it.reg == reg }
            val updated = if (exists) {
                state.registers.map { if (it.reg == reg) it.copy(value = value) else it }
            } else {
                state.registers + RegisterEntry(reg, "Reg 0x${reg.toString(16).uppercase()}", value)
            }
            state.copy(registers = updated)
        }
    }

    private fun applyVfoFreqNow(freqHz: Long, modulation: Modulation) {
        lastUserTuneMs = System.currentTimeMillis()
        enqueueCommand { transport ->
            val tx = TdH3SdrProtocol.buildSetVfoFreq(freqHz, modulation)
            val rx = transport.exchange(tx, TdH3SdrProtocol.RESP_LEN_SET_VFO_FREQ)
            logFrame("TX", tx, force = true)
            logFrame("RX", rx, force = true)
            TdH3SdrProtocol.parseSimpleAck(rx, TdH3SdrProtocol.CMD_SET_VFO_FREQ)
            _uiState.update { state ->
                state.copy(
                    txBlockedWarning = false,
                    liveStatus = state.liveStatus.copy(freqHz = freqHz)
                )
            }
        }
    }

    private suspend fun processPendingCommands(transport: RadioTransport) {
        while (true) {
            val action = pendingCommands.tryReceive().getOrNull() ?: break
            runCatching {
                action(transport)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (err is RadioRejectedException) {
                    _uiState.update { it.copy(txBlockedWarning = true) }
                } else {
                    _uiState.update { it.copy(errorMessage = err.message) }
                }
            }
        }
    }

    private fun startWorker() {
        workerJob?.cancel()
        workerJob = viewModelScope.launch(Dispatchers.IO) {
            val transport = activeTransport ?: return@launch
            var consecutiveErrors = 0
            var bleReconnectAttempts = 0

            while (isActive) {
                if (!transport.isConnected) {
                    if (transport === bleTransport && bleReconnectAttempts < 2) {
                        bleReconnectAttempts++
                        _uiState.update { it.copy(transportLabel = "Reconectando BLE ($bleReconnectAttempts/2)...") }
                        delay(500L)
                        val re = bleTransport.connect()
                        if (re.isSuccess) {
                            consecutiveErrors = 0
                            _uiState.update { it.copy(transportLabel = bleTransport.label, errorMessage = null) }
                            continue
                        }
                    }
                    activeTransport = null
                    _uiState.update {
                        it.copy(
                            connectionState = ConnectionState.DISCONNECTED,
                            transportLabel = "Desconectado",
                            sweepsPerSec = 0f
                        )
                    }
                    break
                }
                try {
                    processPendingCommands(transport)
                    val state = _uiState.value
                    if (state.isSweeping) {
                        val t0 = System.currentTimeMillis()
                        val bins = state.binCount
                        val startHz = (state.centerFreqHz - state.spanHz / 2L).coerceAtLeast(18_000_000L)
                        val stopHz = (startHz + state.spanHz).coerceAtMost(1_300_000_000L)
                        val effStepHz = ((stopHz - startHz) / (bins - 1).coerceAtLeast(1)).coerceAtLeast(10L)

                        // Paso 1: Configurar inicio y retardo de asentamiento (0x06)
                        val startTx = TdH3SdrProtocol.buildSweepSetStart(startHz, state.settleDelay)
                        val startRx = transport.exchange(startTx, TdH3SdrProtocol.RESP_LEN_SWEEP_SET_START)
                        TdH3SdrProtocol.parseSimpleAck(startRx, TdH3SdrProtocol.CMD_SWEEP_SET_START)

                        // Paso 2: En BLE (o simulador) preferir 0x0B 8-bit en ráfaga (4x más rápido), con fallback a 0x07
                        val want8Bit = useFast8BitSweep && bins <= 96 &&
                            (state.connectionState == ConnectionState.CONNECTED_BLE || state.connectionState == ConnectionState.CONNECTED_SIM)
                        val (rawBins, abortedByTx) = if (want8Bit) {
                            try {
                                val runTx = TdH3SdrProtocol.buildSweepRun8Bit(effStepHz, bins)
                                val batchTimeout = (1_200L + bins * 16L).coerceAtMost(6_000L)
                                val runRx = transport.exchange(runTx, 3 + bins, timeoutMs = batchTimeout)
                                logFrame("TX", runTx, force = false)
                                logFrame("RX", runRx.copyOf(minOf(runRx.size, 12)), force = false)
                                TdH3SdrProtocol.parseSweepBatch8Bit(runRx)
                            } catch (rej: RadioRejectedException) {
                                if (rej.rejectedCmd == (TdH3SdrProtocol.CMD_SWEEP_RUN_8BIT.toInt() and 0xFF)) {
                                    // Firmware sin soporte 0x0B: degradar automáticamente a 0x07
                                    useFast8BitSweep = false
                                    val runTx = TdH3SdrProtocol.buildSweepRun(effStepHz, bins)
                                    val batchTimeout = (1_200L + bins * 22L).coerceAtMost(6_000L)
                                    val runRx = transport.exchange(runTx, 3 + bins * 2, timeoutMs = batchTimeout)
                                    TdH3SdrProtocol.parseSweepBatch(runRx)
                                } else {
                                    throw rej
                                }
                            }
                        } else {
                            val runTx = TdH3SdrProtocol.buildSweepRun(effStepHz, bins)
                            val perBinMs = if (state.connectionState == ConnectionState.CONNECTED_BLE) 22L else (4L + state.settleDelay / 20L)
                            val batchTimeout = (1_000L + bins * perBinMs).coerceAtMost(6_000L)
                            val runRx = transport.exchange(runTx, 3 + bins * 2, timeoutMs = batchTimeout)
                            logFrame("TX", runTx, force = false)
                            logFrame("RX", runRx.copyOf(minOf(runRx.size, 12)), force = false)
                            TdH3SdrProtocol.parseSweepBatch(runRx)
                        }

                        val values = FloatArray(rawBins.size)
                        var peakDbm = -160f
                        var peakFreq = startHz

                        for (i in rawBins.indices) {
                            val dbm = TdH3SdrProtocol.rssiRawToDbm(rawBins[i])
                            values[i] = dbm
                            if (dbm > peakDbm) {
                                peakDbm = dbm
                                peakFreq = startHz + i * effStepHz
                            }
                        }

                        // Calcular nivel de señal en la frecuencia sintonizada desde el propio espectro
                        val tunedIdx = (((state.tunedFreqHz - startHz).toFloat() / (stopHz - startHz).coerceAtLeast(1L)) *
                            (values.size - 1)).toInt().coerceIn(0, (values.size - 1).coerceAtLeast(0))
                        val tunedRaw = rawBins.getOrElse(tunedIdx) { 0 }
                        val tunedDbm = values.getOrElse(tunedIdx) { -120f }

                        val elapsedSec = ((System.currentTimeMillis() - t0).coerceAtLeast(1L)) / 1000f
                        val frame = SpectrumFrame(
                            startHz = startHz,
                            stopHz = stopHz,
                            stepHz = effStepHz,
                            binsDbm = values,
                            peakFreqHz = peakFreq,
                            peakDbm = peakDbm,
                            abortedByTx = abortedByTx
                        )

                        consecutiveErrors = 0
                        bleReconnectAttempts = 0
                        _uiState.update { cur ->
                            val prevPeak = cur.peakHoldDbm
                            val nextPeak = if (cur.peakHoldEnabled && !abortedByTx) {
                                if (prevPeak != null && prevPeak.size == values.size) {
                                    FloatArray(values.size) { idx -> maxOf(prevPeak[idx], values[idx]) }
                                } else {
                                    values.copyOf()
                                }
                            } else {
                                if (cur.peakHoldEnabled) prevPeak else null
                            }
                            val nextWf = if (!abortedByTx) {
                                (listOf(values) + cur.waterfall).take(maxWaterfallRows)
                            } else {
                                cur.waterfall
                            }
                            cur.copy(
                                txBlockedWarning = abortedByTx,
                                spectrum = frame,
                                peakHoldDbm = nextPeak,
                                waterfall = nextWf,
                                sweepsPerSec = 1f / elapsedSec,
                                liveStatus = cur.liveStatus.copy(
                                    freqHz = cur.tunedFreqHz,
                                    rssiRaw = tunedRaw,
                                    rssiDbm = tunedDbm,
                                    sMeterBars = barsFromDbm(tunedDbm),
                                    txActive = abortedByTx
                                )
                            )
                        }
                        if (state.connectionState == ConnectionState.CONNECTED_BLE) {
                            delay(25L)
                        }
                    } else {
                        // Modo Escucha / Pausa: consultar GET_STATUS (0x01) sin tocar el PLL
                        val tx = TdH3SdrProtocol.buildGetStatus()
                        val rx = transport.exchange(tx, TdH3SdrProtocol.RESP_LEN_GET_STATUS)
                        logFrame("TX", tx, force = false)
                        logFrame("RX", rx, force = false)
                        val status = TdH3SdrProtocol.parseGetStatus(rx)
                        consecutiveErrors = 0
                        bleReconnectAttempts = 0
                        val allowRadioSync = (System.currentTimeMillis() - lastUserTuneMs) > 1_200L &&
                            status.freqHz in 18_000_000L..1_300_000_000L
                        _uiState.update { cur ->
                            cur.copy(
                                txBlockedWarning = status.txActive,
                                tunedFreqHz = if (allowRadioSync) status.freqHz else cur.tunedFreqHz,
                                modulation = if (allowRadioSync && status.activeModulation != null) status.activeModulation else cur.modulation,
                                audioMonitorEnabled = if (allowRadioSync) status.monitorOpen else cur.audioMonitorEnabled,
                                liveStatus = status
                            )
                        }
                        delay(180L)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (rej: RadioRejectedException) {
                    // TX activo en la radio: pausar brevemente sin cortar el enlace
                    consecutiveErrors = 0
                    _uiState.update {
                        it.copy(
                            txBlockedWarning = true,
                            liveStatus = it.liveStatus.copy(txActive = true)
                        )
                    }
                    delay(250L)
                } catch (e: Exception) {
                    consecutiveErrors++
                    if (consecutiveErrors >= maxConsecutiveErrors) {
                        if (transport === bleTransport && bleReconnectAttempts < 2) {
                            bleReconnectAttempts++
                            _uiState.update { it.copy(transportLabel = "Reconectando BLE ($bleReconnectAttempts/2)...") }
                            runCatching { bleTransport.disconnect() }
                            delay(400L)
                            if (bleTransport.connect().isSuccess) {
                                consecutiveErrors = 0
                                _uiState.update { it.copy(transportLabel = bleTransport.label, errorMessage = null) }
                                continue
                            }
                        }
                        activeTransport = null
                        runCatching { transport.disconnect() }
                        _uiState.update {
                            it.copy(
                                connectionState = ConnectionState.DISCONNECTED,
                                transportLabel = "Error de enlace",
                                sweepsPerSec = 0f,
                                errorMessage = e.message ?: "Se perdió la conexión con la radio"
                            )
                        }
                        break
                    }
                    delay(120L)
                }
            }
        }
    }

    private fun barsFromDbm(dbm: Float): Int = when {
        dbm >= -75f -> 4
        dbm >= -90f -> 3
        dbm >= -105f -> 2
        else -> 1
    }

    private fun logFrame(dir: String, bytes: ByteArray, force: Boolean) {
        if (!force && !_uiState.value.verboseLog) return
        val entry = SerialLogEntry(
            timestampMs = System.currentTimeMillis(),
            direction = dir,
            hex = TdH3SdrProtocol.toHex(bytes)
        )
        _uiState.update { state ->
            state.copy(serialLog = (listOf(entry) + state.serialLog).take(80))
        }
    }

    private fun stopWorker() {
        workerJob?.cancel()
        workerJob = null
    }

    override fun onCleared() {
        super.onCleared()
        bleTransport.stopScan()
        stopWorker()
    }
}
