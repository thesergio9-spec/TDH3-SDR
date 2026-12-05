package com.tdh3.sdr.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import com.tdh3.sdr.protocol.BleDeviceItem
import com.tdh3.sdr.protocol.ConnectionState
import com.tdh3.sdr.protocol.DEFAULT_BAND_PRESETS
import com.tdh3.sdr.protocol.Modulation
import com.tdh3.sdr.protocol.TdH3SdrProtocol
import com.tdh3.sdr.ui.SdrColors
import com.tdh3.sdr.ui.SdrUiState
import com.tdh3.sdr.ui.SdrViewModel
import com.tdh3.sdr.ui.components.SMeterBar
import com.tdh3.sdr.ui.components.SpectrumCanvas
import com.tdh3.sdr.ui.components.WaterfallCanvas
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
fun SdrScreen(
    state: SdrUiState,
    viewModel: SdrViewModel,
    onRequestBleScan: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showFreqDialog by remember { mutableStateOf(false) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var showBleDialog by remember { mutableStateOf(false) }

    val startHz = state.spectrum?.startHz ?: (state.centerFreqHz - state.spanHz / 2L).coerceAtLeast(18_000_000L)
    val stopHz = state.spectrum?.stopHz ?: (startHz + state.spanHz)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(SdrColors.Background)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        val isLandscape = maxWidth > maxHeight

        if (isLandscape) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(
                    modifier = Modifier
                        .weight(1.35f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TxAndErrorBanners(state = state, onDismissError = viewModel::dismissError)
                    SpectrumCanvas(
                        spectrum = state.spectrum,
                        peakHoldDbm = state.peakHoldDbm,
                        tunedFreqHz = state.tunedFreqHz,
                        centerFreqHz = state.centerFreqHz,
                        spanHz = state.spanHz,
                        squelchDbm = state.squelchDbm,
                        onTuneToFreq = { f -> viewModel.setFrequency(f, recenterIfOutside = false) },
                        modifier = Modifier.weight(0.54f)
                    )
                    WaterfallCanvas(
                        rows = state.waterfall,
                        tunedFreqHz = state.tunedFreqHz,
                        startHz = startHz,
                        stopHz = stopHz,
                        onTuneToFreq = { f -> viewModel.setFrequency(f, recenterIfOutside = false) },
                        modifier = Modifier.weight(0.46f)
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ConnectionHeader(
                        state = state,
                        onConnectUsb = viewModel::connectUsb,
                        onConnectBle = {
                            showBleDialog = true
                            onRequestBleScan()
                        },
                        onConnectSim = viewModel::connectSimulator,
                        onDisconnect = viewModel::disconnect
                    )
                    FrequencyCard(
                        state = state,
                        onStepDown = { viewModel.stepFrequency(-1) },
                        onStepUp = { viewModel.stepFrequency(1) },
                        onEditFreq = { showFreqDialog = true },
                        onSave = { showSaveDialog = true }
                    )
                    SMeterBar(
                        rssiDbm = state.liveStatus.rssiDbm,
                        noiseRaw = state.liveStatus.noiseRaw,
                        squelchOpen = state.liveStatus.rssiDbm >= state.squelchDbm
                    )
                    SdrControlsSection(state = state, viewModel = viewModel)
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                ConnectionHeader(
                    state = state,
                    onConnectUsb = viewModel::connectUsb,
                    onConnectBle = {
                        showBleDialog = true
                        onRequestBleScan()
                    },
                    onConnectSim = viewModel::connectSimulator,
                    onDisconnect = viewModel::disconnect
                )
                TxAndErrorBanners(state = state, onDismissError = viewModel::dismissError)
                FrequencyCard(
                    state = state,
                    onStepDown = { viewModel.stepFrequency(-1) },
                    onStepUp = { viewModel.stepFrequency(1) },
                    onEditFreq = { showFreqDialog = true },
                    onSave = { showSaveDialog = true }
                )
                SMeterBar(
                    rssiDbm = state.liveStatus.rssiDbm,
                    noiseRaw = state.liveStatus.noiseRaw,
                    squelchOpen = state.liveStatus.rssiDbm >= state.squelchDbm
                )
                SpectrumCanvas(
                    spectrum = state.spectrum,
                    peakHoldDbm = state.peakHoldDbm,
                    tunedFreqHz = state.tunedFreqHz,
                    centerFreqHz = state.centerFreqHz,
                    spanHz = state.spanHz,
                    squelchDbm = state.squelchDbm,
                    onTuneToFreq = { f -> viewModel.setFrequency(f, recenterIfOutside = false) },
                    modifier = Modifier.weight(0.45f)
                )
                WaterfallCanvas(
                    rows = state.waterfall,
                    tunedFreqHz = state.tunedFreqHz,
                    startHz = startHz,
                    stopHz = stopHz,
                    onTuneToFreq = { f -> viewModel.setFrequency(f, recenterIfOutside = false) },
                    modifier = Modifier.weight(0.35f)
                )
                SdrControlsSection(state = state, viewModel = viewModel)
            }
        }
    }

    if (showFreqDialog) {
        FrequencyInputDialog(
            initialMhz = String.format("%.5f", state.tunedFreqHz / 1_000_000.0),
            onDismiss = { showFreqDialog = false },
            onConfirm = { mhz ->
                val hz = (mhz * 1_000_000.0).roundToLong()
                viewModel.setFrequency(hz, recenterIfOutside = true)
                showFreqDialog = false
            }
        )
    }

    if (showSaveDialog) {
        SaveChannelDialog(
            freqHz = state.tunedFreqHz,
            onDismiss = { showSaveDialog = false },
            onConfirm = { name, notes ->
                viewModel.saveCurrentChannel(name, notes)
                showSaveDialog = false
            }
        )
    }

    if (showBleDialog) {
        BleScannerDialog(
            isScanning = state.isScanningBle,
            devices = state.bleDevices,
            savedBleLabel = state.savedBleLabel,
            onReconnectLast = {
                showBleDialog = false
                viewModel.connectLastBle()
            },
            onRescan = onRequestBleScan,
            onSelect = { dev ->
                showBleDialog = false
                viewModel.connectBle(dev)
            },
            onDismiss = {
                showBleDialog = false
                viewModel.stopBleScan()
            }
        )
    }
}

@Composable
private fun TxAndErrorBanners(
    state: SdrUiState,
    onDismissError: () -> Unit
) {
    if (state.txBlockedWarning || state.liveStatus.txActive) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(SdrColors.Red.copy(alpha = 0.25f))
                .border(1.dp, SdrColors.Red, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "TX ACTIVO DETECTADO — Barrido y escritura RF bloqueados por seguridad",
                color = SdrColors.Red,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp
            )
        }
    }

    if (state.errorMessage != null) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(SdrColors.Red.copy(alpha = 0.16f))
                .border(1.dp, SdrColors.Red.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = state.errorMessage,
                color = SdrColors.Red,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onDismissError) {
                Text("OK", color = SdrColors.Red)
            }
        }
    }
}

@Composable
private fun FrequencyCard(
    state: SdrUiState,
    onStepDown: () -> Unit,
    onStepUp: () -> Unit,
    onEditFreq: () -> Unit,
    onSave: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(SdrColors.Surface)
            .border(1.dp, SdrColors.Border, RoundedCornerShape(10.dp))
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onStepDown) {
            Icon(Icons.Default.Remove, contentDescription = "Bajar paso", tint = SdrColors.Cyan)
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onEditFreq),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = TdH3SdrProtocol.formatFreqMhz(state.tunedFreqHz),
                color = SdrColors.Cyan,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 23.sp
            )
            Text(
                text = "${state.liveStatus.sysMode.label} • ${state.modulation.label} • ${state.binCount} bins • ${String.format("%.1f", state.sweepsPerSec)} sw/s",
                color = SdrColors.TextSecondary,
                fontSize = 11.sp
            )
        }

        IconButton(onClick = onStepUp) {
            Icon(Icons.Default.Add, contentDescription = "Subir paso", tint = SdrColors.Cyan)
        }

        IconButton(onClick = onSave) {
            Icon(Icons.Default.BookmarkAdd, contentDescription = "Guardar canal", tint = SdrColors.Amber)
        }
    }
}

@Composable
private fun SdrControlsSection(
    state: SdrUiState,
    viewModel: SdrViewModel
) {
    // Fila 1: Barrido/Escucha, FM/AM, Peak Hold, Limpiar Peak, Restaurar VFO
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilterChip(
            selected = state.isSweeping,
            onClick = viewModel::toggleSweep,
            label = { Text(if (state.isSweeping) "Barrido" else "Escuchar") },
            leadingIcon = {
                Icon(
                    if (state.isSweeping) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = null
                )
            },
            colors = FilterChipDefaults.filterChipColors(
                selectedContainerColor = SdrColors.Cyan.copy(alpha = 0.2f),
                selectedLabelColor = SdrColors.Cyan
            )
        )

        FilterChip(
            selected = state.audioMonitorEnabled,
            onClick = viewModel::toggleAudioMonitor,
            label = { Text(if (state.audioMonitorEnabled) "Audio ON" else "Monitor") },
            leadingIcon = {
                Icon(
                    if (state.audioMonitorEnabled) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                    contentDescription = null
                )
            },
            colors = FilterChipDefaults.filterChipColors(
                selectedContainerColor = SdrColors.Green.copy(alpha = 0.22f),
                selectedLabelColor = SdrColors.Green
            )
        )

        Modulation.entries.forEach { mod ->
            FilterChip(
                selected = state.modulation == mod,
                onClick = { viewModel.setModulation(mod) },
                label = { Text(mod.label) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = SdrColors.Amber.copy(alpha = 0.2f),
                    selectedLabelColor = SdrColors.Amber
                )
            )
        }

        FilterChip(
            selected = state.peakHoldEnabled,
            onClick = viewModel::togglePeakHold,
            label = { Text("Peak") }
        )

        OutlinedButton(onClick = viewModel::clearPeakHold) {
            Icon(Icons.Default.ClearAll, contentDescription = null, modifier = Modifier.height(15.dp))
            Spacer(Modifier.width(4.dp))
            Text("Limpiar", fontSize = 11.sp)
        }

        OutlinedButton(onClick = viewModel::restoreFactoryRx) {
            Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.height(15.dp))
            Spacer(Modifier.width(4.dp))
            Text("VFO", fontSize = 11.sp)
        }
    }

    // Fila 2: Span y Step
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        listOf(500_000L to "500k", 1_000_000L to "1M", 2_000_000L to "2M", 4_000_000L to "4M").forEach { (span, lbl) ->
            FilterChip(
                selected = state.spanHz == span,
                onClick = { viewModel.setSpan(span) },
                label = { Text("Span $lbl", fontSize = 11.sp) }
            )
        }

        listOf(5_000L to "5k", 12_500L to "12.5k", 25_000L to "25k", 50_000L to "50k").forEach { (step, lbl) ->
            FilterChip(
                selected = state.stepHz == step,
                onClick = { viewModel.setStep(step) },
                label = { Text("Paso $lbl", fontSize = 11.sp) }
            )
        }
    }

    // Fila 3: Sliders de Squelch y Settle Delay
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "SQL ${state.squelchDbm.toInt()}",
            color = SdrColors.TextSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier.width(56.dp)
        )
        Slider(
            value = state.squelchDbm,
            onValueChange = viewModel::setSquelchDbm,
            valueRange = -125f..-55f,
            modifier = Modifier
                .weight(1f)
                .height(22.dp)
        )
        Text(
            text = "PLL ${state.settleDelay}",
            color = SdrColors.TextSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier.width(54.dp)
        )
        Slider(
            value = state.settleDelay.toFloat(),
            onValueChange = { viewModel.setSettleDelay(it.roundToInt()) },
            valueRange = 20f..255f,
            modifier = Modifier
                .weight(0.75f)
                .height(22.dp)
        )
    }

    // Fila 4: Presets de bandas
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        DEFAULT_BAND_PRESETS.forEach { preset ->
            OutlinedButton(
                onClick = { viewModel.selectBandPreset(preset) },
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(preset.name, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun ConnectionHeader(
    state: SdrUiState,
    onConnectUsb: () -> Unit,
    onConnectBle: () -> Unit,
    onConnectSim: () -> Unit,
    onDisconnect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(SdrColors.Surface)
            .border(1.dp, SdrColors.Border, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            val dotColor = when (state.connectionState) {
                ConnectionState.CONNECTED_USB -> SdrColors.Green
                ConnectionState.CONNECTED_BLE -> SdrColors.Cyan
                ConnectionState.CONNECTED_SIM -> SdrColors.Amber
                ConnectionState.CONNECTING -> SdrColors.Cyan
                ConnectionState.DISCONNECTED -> SdrColors.Red
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .height(8.dp)
                        .width(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(dotColor)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = state.connectionState.label,
                    color = SdrColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp
                )
            }
            Text(
                text = state.transportLabel,
                color = SdrColors.TextSecondary,
                fontSize = 10.sp
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (state.connectionState == ConnectionState.DISCONNECTED) {
                Button(
                    onClick = onConnectBle,
                    colors = ButtonDefaults.buttonColors(containerColor = SdrColors.Cyan)
                ) {
                    Icon(Icons.Default.Bluetooth, contentDescription = null, modifier = Modifier.height(15.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("BT", fontSize = 11.sp)
                }
                OutlinedButton(onClick = onConnectUsb) {
                    Icon(Icons.Default.Usb, contentDescription = null, modifier = Modifier.height(15.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("USB", fontSize = 11.sp)
                }
                OutlinedButton(onClick = onConnectSim) {
                    Text("Sim", fontSize = 11.sp)
                }
            } else {
                OutlinedButton(onClick = onDisconnect) {
                    Text("Desconectar", fontSize = 11.sp, color = SdrColors.Red)
                }
            }
        }
    }
}

@Composable
private fun BleScannerDialog(
    isScanning: Boolean,
    devices: List<BleDeviceItem>,
    savedBleLabel: String?,
    onReconnectLast: () -> Unit,
    onRescan: () -> Unit,
    onSelect: (BleDeviceItem) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Conectar TD-H3 por BLE", fontSize = 16.sp)
                if (isScanning) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .height(18.dp)
                            .width(18.dp),
                        strokeWidth = 2.dp,
                        color = SdrColors.Cyan
                    )
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Activá Bluetooth en el menú de tu TD-H3 (en td-h3-fw: MENU → 50 BLUETOOTH → ON) y seleccionala abajo:",
                    fontSize = 11.sp,
                    color = SdrColors.TextSecondary
                )
                if (savedBleLabel != null) {
                    Button(
                        onClick = onReconnectLast,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SdrColors.Cyan.copy(alpha = 0.2f),
                            contentColor = SdrColors.Cyan
                        )
                    ) {
                        Icon(Icons.Default.Bluetooth, contentDescription = null, modifier = Modifier.height(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Reconectar rápido: $savedBleLabel", fontSize = 11.sp, maxLines = 1)
                    }
                }
                if (devices.isEmpty()) {
                    Text(
                        text = if (isScanning) "Buscando radios BLE cercanas..." else "No se encontraron dispositivos BLE.",
                        fontSize = 12.sp,
                        color = SdrColors.Amber
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.height(220.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(devices, key = { it.address }) { dev ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        if (dev.isLikelyTdH3) SdrColors.Cyan.copy(alpha = 0.14f) else SdrColors.SurfaceElevated
                                    )
                                    .border(
                                        1.dp,
                                        if (dev.isLikelyTdH3) SdrColors.Cyan else SdrColors.Border,
                                        RoundedCornerShape(8.dp)
                                    )
                                    .clickable { onSelect(dev) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = dev.name,
                                        color = if (dev.isLikelyTdH3) SdrColors.Cyan else SdrColors.TextPrimary,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp
                                    )
                                    Text(
                                        text = dev.address,
                                        color = SdrColors.TextSecondary,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp
                                    )
                                }
                                Text(
                                    text = "${dev.rssi} dBm",
                                    color = SdrColors.Amber,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onRescan) { Text("Re-escanear") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cerrar") }
        }
    )
}

@Composable
private fun FrequencyInputDialog(
    initialMhz: String,
    onDismiss: () -> Unit,
    onConfirm: (Double) -> Unit
) {
    var text by remember { mutableStateOf(initialMhz) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sintonizar frecuencia (MHz)") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("18.00000 – 1300.00000 MHz") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    text.replace(',', '.').toDoubleOrNull()?.let(onConfirm)
                }
            ) {
                Text("Sintonizar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )
}

@Composable
private fun SaveChannelDialog(
    freqHz: Long,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Guardar ${TdH3SdrProtocol.formatFreqMhz(freqHz)}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Nombre del canal") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Notas (opcional)") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name, notes) }) {
                Text("Guardar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )
}
