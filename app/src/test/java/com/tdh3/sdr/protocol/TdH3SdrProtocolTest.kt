package com.tdh3.sdr.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TdH3SdrProtocolTest {

    @Test
    fun buildAndParseGetStatusV2() {
        val tx = TdH3SdrProtocol.buildGetStatus()
        assertArrayEquals(byteArrayOf(0x53, 0x01, 0, 0, 0, 0, 0), tx)

        // 146.52000 MHz = 14_652_000 (0x00DF9260)
        val rx = byteArrayOf(
            0x53, 0x01,
            0x00, 0xDF.toByte(), 0x92.toByte(), 0x60,
            0x00, 0x7A, // rssi = 122 -> -99.0 dBm
            0x00, 0x18, // noise = 24
            0x03,       // s-meter bars = 3
            0x10,       // UNLOCK mode
            0x03        // flags: TX_ACTIVE=1, RX_AWAKE=1
        )
        val status = TdH3SdrProtocol.parseGetStatus(rx)
        assertEquals(146_520_000L, status.freqHz)
        assertEquals(122, status.rssiRaw)
        assertEquals(-99.0f, status.rssiDbm, 0.01f)
        assertEquals(24, status.noiseRaw)
        assertEquals(3, status.sMeterBars)
        assertEquals(SysMode.UNLOCK, status.sysMode)
        assertTrue(status.txActive)
        assertTrue(status.rxAwake)
    }

    @Test
    fun buildAndParseTuneAndRssi() {
        val tx = TdH3SdrProtocol.buildTuneAndRssi(18_100_000L, settleDelay = 5)
        assertArrayEquals(
            byteArrayOf(0x53, 0x02, 0x00, 0x1B, 0x9E.toByte(), 0x50, 0x05),
            tx
        )
        val raw = TdH3SdrProtocol.parseTuneAndRssi(byteArrayOf(0x53, 0x02, 0x00, 0x80.toByte()))
        assertEquals(128, raw)
        assertEquals(-96.0f, TdH3SdrProtocol.rssiRawToDbm(raw), 0.01f)
    }

    @Test
    fun buildAndParseSetModAndSafeRegisterGuard() {
        assertArrayEquals(
            byteArrayOf(0x53, 0x03, 0x01, 0, 0, 0, 0),
            TdH3SdrProtocol.buildSetMod(Modulation.AM)
        )
        assertEquals(Modulation.AM, TdH3SdrProtocol.parseSetMod(byteArrayOf(0x53, 0x03, 0x01)))

        // Registros seguros permitidos
        assertTrue(TdH3SdrProtocol.isSafeBkRegisterWrite(0x47, 0x6740))
        assertTrue(TdH3SdrProtocol.isSafeBkRegisterWrite(0x30, 0xBFF1))
        assertArrayEquals(
            byteArrayOf(0x53, 0x05, 0x47, 0x67, 0x40, 0, 0),
            TdH3SdrProtocol.buildWriteBkReg(0x47, 0x6740)
        )

        // Registros peligrosos (PA bias 0x36 y bits TX/PA en Reg 0x30) bloqueados
        assertFalse(TdH3SdrProtocol.isSafeBkRegisterWrite(0x36, 0x0000))
        assertFalse(TdH3SdrProtocol.isSafeBkRegisterWrite(0x30, 0xC1FE))
        assertFalse(TdH3SdrProtocol.isSafeBkRegisterWrite(0x30, 0x4000))
        assertFalse(TdH3SdrProtocol.isSafeBkRegisterWrite(0x30, 0x0008))
        try {
            TdH3SdrProtocol.buildWriteBkReg(0x30, 0xC1FE)
            fail("Debió bloquear escritura con bits TX en Reg 0x30")
        } catch (_: IllegalArgumentException) {
            // OK
        }
    }

    @Test
    fun batchSweepParsingAndTxAbortSentinel() {
        val startTx = TdH3SdrProtocol.buildSweepSetStart(145_000_000L, settleDelay = 4)
        assertEquals(TdH3SdrProtocol.CMD_SWEEP_SET_START, startTx[1])
        val runTx = TdH3SdrProtocol.buildSweepRun(25_000L, 4)
        assertEquals(TdH3SdrProtocol.CMD_SWEEP_RUN, runTx[1])
        assertEquals(4, runTx[5].toInt() and 0xFF)

        val rx = byteArrayOf(
            0x53, 0x07, 0x03,
            0x00, 0x64,             // bin 0 = 100
            0x00, 0x80.toByte(),    // bin 1 = 128
            0xFF.toByte(), 0xFF.toByte() // bin 2 = TX abort sentinel
        )
        val (bins, aborted) = TdH3SdrProtocol.parseSweepBatch(rx)
        assertEquals(3, bins.size)
        assertEquals(100, bins[0])
        assertEquals(128, bins[1])
        assertEquals(0, bins[2])
        assertTrue(aborted)
    }

    @Test
    fun frameResyncSkipsLeadingGarbageAndHandlesRejection() {
        // Basura previa antes de una respuesta TUNE_AND_RSSI válida
        val noisy = byteArrayOf(
            0x00, 0xFF.toByte(), 0x53, 0x99.toByte(), 0x12,
            0x53, 0x02, 0x00, 0x90.toByte()
        )
        val aligned = TdH3SdrProtocol.extractAlignedFrame(noisy, TdH3SdrProtocol.CMD_TUNE_AND_RSSI, 4)
        assertNotNull(aligned)
        assertEquals(0x90, TdH3SdrProtocol.parseTuneAndRssi(aligned!!))

        // Rechazo 53 EE 07 precedido por basura
        val rejected = byteArrayOf(0xAA.toByte(), 0x53, 0xEE.toByte(), 0x07)
        val alignedRej = TdH3SdrProtocol.extractAlignedFrame(rejected, TdH3SdrProtocol.CMD_SWEEP_RUN, 10)
        assertNotNull(alignedRej)
        try {
            TdH3SdrProtocol.checkNotRejected(alignedRej!!)
            fail("Debió lanzar RadioRejectedException")
        } catch (e: RadioRejectedException) {
            assertEquals(0x07, e.rejectedCmd)
        }

        // Trama incompleta devuelve null
        assertNull(TdH3SdrProtocol.extractAlignedFrame(byteArrayOf(0x53, 0x02, 0x00), TdH3SdrProtocol.CMD_TUNE_AND_RSSI, 4))
    }

    @Test
    fun computeSweepBinsMatchesSpanOverStep() {
        assertEquals(81, TdH3SdrProtocol.computeSweepBins(2_000_000L, 25_000L))
        assertEquals(128, TdH3SdrProtocol.computeSweepBins(10_000_000L, 12_500L))
        assertEquals(16, TdH3SdrProtocol.computeSweepBins(100_000L, 50_000L))
    }

    @Test
    fun simulatorV2BatchSweepAndTxGuardRoundTrip() = runBlocking {
        val sim = SimulatorTransport()
        assertTrue(sim.connect().isSuccess)

        // Barrido por lotes 146.0 - 147.0 MHz (41 bins de 25 kHz) incluye portadora en 146.520 MHz
        val startRx = sim.exchange(
            TdH3SdrProtocol.buildSweepSetStart(146_000_000L, 4),
            TdH3SdrProtocol.RESP_LEN_SWEEP_SET_START
        )
        TdH3SdrProtocol.parseSimpleAck(startRx, TdH3SdrProtocol.CMD_SWEEP_SET_START)

        val runRx = sim.exchange(
            TdH3SdrProtocol.buildSweepRun(25_000L, 41),
            3 + 41 * 2
        )
        val (bins, aborted) = TdH3SdrProtocol.parseSweepBatch(runRx)
        assertFalse(aborted)
        assertEquals(41, bins.size)
        val maxDbm = bins.maxOf { TdH3SdrProtocol.rssiRawToDbm(it) }
        assertTrue("Se esperaba pico fuerte cerca de 146.52 MHz, obtenido $maxDbm", maxDbm > -75f)

        // Barrido rápido 8-bit (0x0B) + modulación USB (SSB)
        val usbRx = sim.exchange(TdH3SdrProtocol.buildSetMod(Modulation.USB), TdH3SdrProtocol.RESP_LEN_SET_MOD)
        assertEquals(Modulation.USB, TdH3SdrProtocol.parseSetMod(usbRx))

        val run8Rx = sim.exchange(
            TdH3SdrProtocol.buildSweepRun8Bit(25_000L, 41),
            3 + 41
        )
        val (bins8, aborted8) = TdH3SdrProtocol.parseSweepBatch8Bit(run8Rx)
        assertFalse(aborted8)
        assertEquals(41, bins8.size)
        val maxDbm8 = bins8.maxOf { TdH3SdrProtocol.rssiRawToDbm(it) }
        assertTrue("Se esperaba pico fuerte 8-bit cerca de 146.52 MHz, obtenido $maxDbm8", maxDbm8 > -75f)

        // Restaurar RX
        val rstRx = sim.exchange(TdH3SdrProtocol.buildRestoreRx(), TdH3SdrProtocol.RESP_LEN_RESTORE_RX)
        TdH3SdrProtocol.parseSimpleAck(rstRx, TdH3SdrProtocol.CMD_RESTORE_RX)

        // Cambiar VFO real (0x09) y comprobar que GET_STATUS refleja la nueva frecuencia
        val vfoRx = sim.exchange(
            TdH3SdrProtocol.buildSetVfoFreq(121_500_000L, Modulation.AM),
            TdH3SdrProtocol.RESP_LEN_SET_VFO_FREQ
        )
        TdH3SdrProtocol.parseSimpleAck(vfoRx, TdH3SdrProtocol.CMD_SET_VFO_FREQ)
        val stVfo = TdH3SdrProtocol.parseGetStatus(
            sim.exchange(TdH3SdrProtocol.buildGetStatus(), TdH3SdrProtocol.RESP_LEN_GET_STATUS)
        )
        assertEquals(121_500_000L, stVfo.freqHz)

        // Activar Audio Monitor (0x0A)
        val monRx = sim.exchange(
            TdH3SdrProtocol.buildSetAudioMonitor(true),
            TdH3SdrProtocol.RESP_LEN_SET_AUDIO_MONITOR
        )
        assertTrue(TdH3SdrProtocol.parseAudioMonitor(monRx))

        // Simular TX activo: GET_STATUS informa txActive=true y SWEEP_RUN es rechazado
        sim.simulatedTxActive = true
        val stRx = sim.exchange(TdH3SdrProtocol.buildGetStatus(), TdH3SdrProtocol.RESP_LEN_GET_STATUS)
        assertTrue(TdH3SdrProtocol.parseGetStatus(stRx).txActive)
        try {
            sim.exchange(TdH3SdrProtocol.buildSweepRun(25_000L, 16), 3 + 32)
            fail("Debió rechazar SWEEP_RUN mientras TX está activo")
        } catch (e: RadioRejectedException) {
            assertEquals(0x07, e.rejectedCmd)
        }

        sim.disconnect()
    }
}
