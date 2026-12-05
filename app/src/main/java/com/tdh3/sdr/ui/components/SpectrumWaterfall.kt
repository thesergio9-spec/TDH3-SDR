package com.tdh3.sdr.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tdh3.sdr.protocol.SpectrumFrame
import com.tdh3.sdr.protocol.TdH3SdrProtocol
import com.tdh3.sdr.ui.SdrColors
import kotlin.math.roundToLong

private const val MIN_DBM = -130f
private const val MAX_DBM = -45f

// Tabla LUT de 256 colores ARGB térmicos para renderizado instantáneo del waterfall
private val WATERFALL_LUT: IntArray = IntArray(256) { idx ->
    val x = idx / 255f
    val r: Float
    val g: Float
    val b: Float
    when {
        x < 0.25f -> {
            val k = x / 0.25f
            r = 0f; g = k * 0.25f; b = 0.15f + k * 0.55f
        }
        x < 0.50f -> {
            val k = (x - 0.25f) / 0.25f
            r = 0f; g = 0.25f + k * 0.65f; b = 0.70f + k * 0.30f
        }
        x < 0.75f -> {
            val k = (x - 0.50f) / 0.25f
            r = k * 0.95f; g = 0.90f; b = 1f - k
        }
        else -> {
            val k = (x - 0.75f) / 0.25f
            r = 1f; g = 0.90f - k * 0.75f; b = 0f
        }
    }
    (0xFF shl 24) or
        (((r * 255f).toInt().coerceIn(0, 255)) shl 16) or
        (((g * 255f).toInt().coerceIn(0, 255)) shl 8) or
        ((b * 255f).toInt().coerceIn(0, 255))
}

@Composable
fun SMeterBar(
    rssiDbm: Float,
    noiseRaw: Int,
    squelchOpen: Boolean,
    modifier: Modifier = Modifier
) {
    val sUnit = TdH3SdrProtocol.dbmToSUnit(rssiDbm)
    val norm = ((rssiDbm - MIN_DBM) / (MAX_DBM - MIN_DBM)).coerceIn(0f, 1f)
    val totalSegments = 16
    val activeSegments = (norm * totalSegments).toInt()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(SdrColors.Surface)
            .border(1.dp, SdrColors.Border, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "S-METER: $sUnit (${String.format("%.1f", rssiDbm)} dBm)",
                color = SdrColors.Cyan,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "NOISE: $noiseRaw",
                    color = SdrColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
                Text(
                    text = if (squelchOpen) "SQL OPEN" else "SQL CLOSED",
                    color = if (squelchOpen) SdrColors.Green else SdrColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp
                )
            }
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .height(10.dp)
        ) {
            val gap = 4.dp.toPx()
            val segW = (size.width - gap * (totalSegments - 1)) / totalSegments
            for (i in 0 until totalSegments) {
                val color = when {
                    i >= activeSegments -> Color(0xFF1F2A3A)
                    i >= 12 -> SdrColors.Red
                    i >= 8 -> SdrColors.Amber
                    else -> SdrColors.Green
                }
                drawRect(
                    color = color,
                    topLeft = Offset(i * (segW + gap), 0f),
                    size = Size(segW, size.height)
                )
            }
        }
    }
}

@Composable
fun SpectrumCanvas(
    spectrum: SpectrumFrame?,
    peakHoldDbm: FloatArray?,
    tunedFreqHz: Long,
    centerFreqHz: Long,
    spanHz: Long,
    squelchDbm: Float,
    onTuneToFreq: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val startHz = spectrum?.startHz ?: (centerFreqHz - spanHz / 2L).coerceAtLeast(18_000_000L)
    val stopHz = spectrum?.stopHz ?: (startHz + spanHz)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF070B11))
            .border(1.dp, SdrColors.Border, RoundedCornerShape(10.dp))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(startHz, stopHz) {
                    detectTapGestures { offset ->
                        val ratio = (offset.x / size.width).coerceIn(0f, 1f)
                        val freq = startHz + ((stopHz - startHz) * ratio).roundToLong()
                        onTuneToFreq(freq)
                    }
                }
                .pointerInput(startHz, stopHz) {
                    detectHorizontalDragGestures { change, _ ->
                        change.consume()
                        val ratio = (change.position.x / size.width).coerceIn(0f, 1f)
                        val freq = startHz + ((stopHz - startHz) * ratio).roundToLong()
                        onTuneToFreq(freq)
                    }
                }
        ) {
            val w = size.width
            val h = size.height

            val gridDbms = listOf(-120f, -100f, -80f, -60f)
            for (g in gridDbms) {
                val y = h - ((g - MIN_DBM) / (MAX_DBM - MIN_DBM)).coerceIn(0f, 1f) * h
                drawLine(
                    color = Color(0xFF192434),
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = 1.dp.toPx()
                )
            }

            for (i in 1..3) {
                val x = w * (i / 4f)
                drawLine(
                    color = Color(0xFF192434),
                    start = Offset(x, 0f),
                    end = Offset(x, h),
                    strokeWidth = 1.dp.toPx()
                )
            }

            val sqlY = h - ((squelchDbm - MIN_DBM) / (MAX_DBM - MIN_DBM)).coerceIn(0f, 1f) * h
            drawLine(
                color = SdrColors.Amber.copy(alpha = 0.65f),
                start = Offset(0f, sqlY),
                end = Offset(w, sqlY),
                strokeWidth = 1.2.dp.toPx()
            )

            if (peakHoldDbm != null && peakHoldDbm.size >= 2) {
                val peakPath = Path()
                for (i in peakHoldDbm.indices) {
                    val x = (i.toFloat() / (peakHoldDbm.size - 1)) * w
                    val y = h - ((peakHoldDbm[i] - MIN_DBM) / (MAX_DBM - MIN_DBM)).coerceIn(0f, 1f) * h
                    if (i == 0) peakPath.moveTo(x, y) else peakPath.lineTo(x, y)
                }
                drawPath(
                    path = peakPath,
                    color = SdrColors.Amber.copy(alpha = 0.55f),
                    style = Stroke(width = 1.2.dp.toPx())
                )
            }

            val bins = spectrum?.binsDbm
            if (bins != null && bins.size >= 2) {
                val linePath = Path()
                val fillPath = Path()
                for (i in bins.indices) {
                    val x = (i.toFloat() / (bins.size - 1)) * w
                    val y = h - ((bins[i] - MIN_DBM) / (MAX_DBM - MIN_DBM)).coerceIn(0f, 1f) * h
                    if (i == 0) {
                        linePath.moveTo(x, y)
                        fillPath.moveTo(x, h)
                        fillPath.lineTo(x, y)
                    } else {
                        linePath.lineTo(x, y)
                        fillPath.lineTo(x, y)
                    }
                }
                fillPath.lineTo(w, h)
                fillPath.close()

                drawPath(
                    path = fillPath,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            SdrColors.Cyan.copy(alpha = 0.40f),
                            SdrColors.Cyan.copy(alpha = 0.03f)
                        )
                    )
                )
                drawPath(
                    path = linePath,
                    color = SdrColors.Cyan,
                    style = Stroke(
                        width = 1.8.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )
            }

            if (stopHz > startHz) {
                val ratio = ((tunedFreqHz - startHz).toFloat() / (stopHz - startHz)).coerceIn(0f, 1f)
                val cx = ratio * w
                drawLine(
                    color = SdrColors.Red.copy(alpha = 0.85f),
                    start = Offset(cx, 0f),
                    end = Offset(cx, h),
                    strokeWidth = 1.6.dp.toPx()
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = TdH3SdrProtocol.formatFreqMhz(startHz),
                color = SdrColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp
            )
            if (spectrum != null) {
                Text(
                    text = "PEAK ${TdH3SdrProtocol.formatFreqMhz(spectrum.peakFreqHz)} (${String.format("%.0f", spectrum.peakDbm)} dBm)",
                    color = SdrColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
            }
            Text(
                text = TdH3SdrProtocol.formatFreqMhz(stopHz),
                color = SdrColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp
            )
        }
    }
}

/**
 * Waterfall acelerado por Bitmap + LUT de 256 colores: dibuja toda la cascada en 1 solo drawImage().
 */
@Composable
fun WaterfallCanvas(
    rows: List<FloatArray>,
    tunedFreqHz: Long,
    startHz: Long,
    stopHz: Long,
    onTuneToFreq: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val imageBitmap = remember(rows) {
        if (rows.isEmpty()) {
            null
        } else {
            val cols = rows.first().size.coerceAtLeast(1)
            val rowCount = rows.size.coerceAtMost(96)
            val pixels = IntArray(cols * rowCount)
            val range = MAX_DBM - MIN_DBM
            for (r in 0 until rowCount) {
                val bins = rows[r]
                val rowOffset = r * cols
                val limit = minOf(cols, bins.size)
                for (c in 0 until limit) {
                    val lutIdx = (((bins[c] - MIN_DBM) / range) * 255f).toInt().coerceIn(0, 255)
                    pixels[rowOffset + c] = WATERFALL_LUT[lutIdx]
                }
            }
            Bitmap.createBitmap(pixels, cols, rowCount, Bitmap.Config.ARGB_8888).asImageBitmap()
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF05080D))
            .border(1.dp, SdrColors.Border, RoundedCornerShape(10.dp))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(startHz, stopHz) {
                    detectTapGestures { offset ->
                        if (stopHz > startHz) {
                            val ratio = (offset.x / size.width).coerceIn(0f, 1f)
                            onTuneToFreq(startHz + ((stopHz - startHz) * ratio).roundToLong())
                        }
                    }
                }
        ) {
            if (imageBitmap != null) {
                drawImage(
                    image = imageBitmap,
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1)),
                    filterQuality = FilterQuality.Low
                )
            }

            if (stopHz > startHz) {
                val ratio = ((tunedFreqHz - startHz).toFloat() / (stopHz - startHz)).coerceIn(0f, 1f)
                val cx = ratio * size.width
                drawLine(
                    color = SdrColors.Red.copy(alpha = 0.70f),
                    start = Offset(cx, 0f),
                    end = Offset(cx, size.height),
                    strokeWidth = 1.2.dp.toPx()
                )
            }
        }
    }
}
