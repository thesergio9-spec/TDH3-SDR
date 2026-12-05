package com.tdh3.sdr.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tdh3.sdr.protocol.TdH3SdrProtocol
import com.tdh3.sdr.ui.SdrColors
import com.tdh3.sdr.ui.SdrUiState
import com.tdh3.sdr.ui.SdrViewModel

@Composable
fun Bk4819DebugScreen(
    state: SdrUiState,
    viewModel: SdrViewModel,
    modifier: Modifier = Modifier
) {
    var regInput by remember { mutableStateOf("67") }
    var valInput by remember { mutableStateOf("0000") }
    var pendingWrite by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var blockedWarning by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(SdrColors.Background)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Registros BK4819 (0x00–0x7F)",
                    color = SdrColors.Cyan,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
                IconButton(onClick = viewModel::refreshKeyRegisters) {
                    Icon(Icons.Default.Refresh, contentDescription = "Actualizar", tint = SdrColors.Cyan)
                }
            }
        }

        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(SdrColors.Surface)
                    .border(1.dp, SdrColors.Border, RoundedCornerShape(10.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Protección RF activa: Reg 0x36 (PA) y bits TX/PA de Reg 0x30 están bloqueados en app y firmware.",
                    color = SdrColors.Amber,
                    fontSize = 11.sp
                )

                if (blockedWarning != null) {
                    Text(
                        text = blockedWarning!!,
                        color = SdrColors.Red,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = regInput,
                        onValueChange = { regInput = it; blockedWarning = null },
                        label = { Text("Reg (Hex)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = valInput,
                        onValueChange = { valInput = it; blockedWarning = null },
                        label = { Text("Valor 16b (Hex)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            regInput.trim().toIntOrNull(16)?.let { viewModel.readBkRegister(it) }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = SdrColors.Cyan),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Leer Reg")
                    }
                    OutlinedButton(
                        onClick = {
                            val r = regInput.trim().toIntOrNull(16)
                            val v = valInput.trim().toIntOrNull(16)
                            if (r != null && v != null) {
                                if (!TdH3SdrProtocol.isSafeBkRegisterWrite(r, v)) {
                                    blockedWarning = "Bloqueado: 0x${r.toString(16).uppercase()}=0x${v.toString(16).uppercase()} habilita TX/PA."
                                } else {
                                    pendingWrite = r to v
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Escribir Reg", color = SdrColors.Amber)
                    }
                }
            }
        }

        items(state.registers, key = { it.reg }) { entry ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(SdrColors.Surface)
                    .border(1.dp, SdrColors.Border, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "0x${entry.reg.toString(16).uppercase().padStart(2, '0')} • ${entry.name}",
                        color = SdrColors.TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp
                    )
                    if (entry.description.isNotEmpty()) {
                        Text(
                            text = entry.description,
                            color = SdrColors.TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                }
                Text(
                    text = entry.value?.let { "0x${it.toString(16).uppercase().padStart(4, '0')}" } ?: "----",
                    color = SdrColors.Cyan,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Consola Serial TX/RX",
                    color = SdrColors.Amber,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Log barrido", color = SdrColors.TextSecondary, fontSize = 11.sp)
                    Switch(
                        checked = state.verboseLog,
                        onCheckedChange = { viewModel.toggleVerboseLog() }
                    )
                    OutlinedButton(onClick = viewModel::clearSerialLog) {
                        Text("Limpiar", fontSize = 11.sp)
                    }
                }
            }
        }

        items(state.serialLog) { log ->
            Text(
                text = "${log.direction}: ${log.hex}",
                color = if (log.direction == "TX") SdrColors.Amber else SdrColors.Green,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp
            )
        }
    }

    pendingWrite?.let { (reg, value) ->
        AlertDialog(
            onDismissRequest = { pendingWrite = null },
            title = { Text("Confirmar escritura BK4819") },
            text = {
                Text(
                    "¿Escribir 0x${value.toString(16).uppercase().padStart(4, '0')} en el registro " +
                        "0x${reg.toString(16).uppercase().padStart(2, '0')} del BK4819?"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.writeBkRegister(reg, value)
                    pendingWrite = null
                }) {
                    Text("Escribir", color = SdrColors.Amber)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingWrite = null }) {
                    Text("Cancelar")
                }
            }
        )
    }
}
