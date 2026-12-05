package com.tdh3.sdr.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tdh3.sdr.protocol.DEFAULT_BAND_PRESETS
import com.tdh3.sdr.protocol.TdH3SdrProtocol
import com.tdh3.sdr.ui.SdrColors
import com.tdh3.sdr.ui.SdrUiState
import com.tdh3.sdr.ui.SdrViewModel

@Composable
fun ChannelsScreen(
    state: SdrUiState,
    viewModel: SdrViewModel,
    onNavigateToSdr: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(SdrColors.Background)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text(
                text = "Memorias Guardadas",
                color = SdrColors.Cyan,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                modifier = Modifier.padding(bottom = 4.dp)
            )
        }

        items(state.savedChannels, key = { it.id }) { ch ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(SdrColors.Surface)
                    .border(1.dp, SdrColors.Border, RoundedCornerShape(10.dp))
                    .clickable {
                        viewModel.tuneChannel(ch)
                        onNavigateToSdr()
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = ch.name,
                        color = SdrColors.TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                    Text(
                        text = "${TdH3SdrProtocol.formatFreqMhz(ch.freqHz)} • ${ch.modulation.label}" +
                            if (ch.notes.isNotEmpty()) " • ${ch.notes}" else "",
                        color = SdrColors.Cyan,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                }
                IconButton(onClick = {
                    viewModel.tuneChannel(ch)
                    onNavigateToSdr()
                }) {
                    Icon(Icons.Default.PlayArrow, contentDescription = "Sintonizar", tint = SdrColors.Green)
                }
                IconButton(onClick = { viewModel.deleteChannel(ch.id) }) {
                    Icon(Icons.Default.Delete, contentDescription = "Borrar", tint = SdrColors.Red)
                }
            }
        }

        item {
            Text(
                text = "Bandas del TD-H3 (RX 18–1300 MHz)",
                color = SdrColors.Amber,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)
            )
        }

        items(DEFAULT_BAND_PRESETS) { preset ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(SdrColors.Surface)
                    .border(1.dp, SdrColors.Border, RoundedCornerShape(10.dp))
                    .clickable {
                        viewModel.selectBandPreset(preset)
                        onNavigateToSdr()
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = preset.name,
                        color = SdrColors.TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                    Text(
                        text = "Centro ${TdH3SdrProtocol.formatFreqMhz(preset.centerHz)} • Span ${preset.spanHz / 1_000_000} MHz • ${preset.modulation.label}",
                        color = SdrColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                }
                Text(
                    text = if (preset.txAllowed) "RX/TX" else "SOLO RX",
                    color = if (preset.txAllowed) SdrColors.Green else SdrColors.Amber,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp
                )
            }
        }
    }
}
