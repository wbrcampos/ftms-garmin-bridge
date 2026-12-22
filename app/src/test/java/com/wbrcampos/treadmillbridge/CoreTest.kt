package com.wbrcampos.treadmillbridge

import com.wbrcampos.treadmillbridge.core.*
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun csc(revs: Int, time: Int) =
        b(1, revs and 255, revs shr 8, 0, 0, time and 255, (time shr 8) and 255)

    @Test fun `le velocidade distancia e inclinacao da esteira`() {
        // flags: distância + inclinação; 10,00 km/h; 1500 m; 1,2%; rampa 0
        val d = Ftms.parse(b(0x0C, 0, 0xE8, 0x03, 0xDC, 0x05, 0, 12, 0, 0, 0))!!
        assertEquals(10.0, d.speedKmh!!, 1e-9)
        assertEquals(1500, d.distanceM)
        assertEquals(1.2, d.inclinePct!!, 1e-9)
    }

    @Test fun `pula velocidade media antes da distancia`() {
        val d = Ftms.parse(b(0x06, 0, 0xE8, 0x03, 0x20, 0x03, 100, 0, 0))!!
        assertEquals(100, d.distanceM)
    }

    @Test fun `pacote complementar nao traz velocidade`() {
        val d = Ftms.parse(b(0x05, 0, 100, 0, 0))!!
        assertNull(d.speedKmh)
        assertEquals(100, d.distanceM)
    }

    @Test fun `pacote truncado nao quebra`() {
        assertNull(Ftms.parse(b(0)))
        assertNull(Ftms.parse(b(0, 0, 1)))
    }

    @Test fun `sensor da bike vira velocidade e zera ao parar`() {
        val r = CscReader()
        r.update(csc(100, 65000), 1_000)
        r.update(csc(104, (65000 + 1024) and 0xFFFF), 2_000) // relógio dá a volta
        assertEquals(4 * 2.105 * 3.6, r.speedKmh(2105), 1e-6)
        r.update(csc(104, (65000 + 1024) and 0xFFFF), 6_000)
        assertEquals(0.0, r.speedKmh(2105), 0.0)
    }

    @Test fun `sensor da bike retoma depois de pausa longa`() {
        val r = CscReader()
        r.update(csc(10, 0), 0)
        r.update(csc(12, 1024), 1_000)
        r.update(csc(12, 1024), 90_000)
        r.update(csc(13, 5000), 91_000)
        r.update(csc(15, 6024), 92_000)
        assertEquals(2 * 2.0 * 3.6, r.speedKmh(2000), 1e-6)
    }

    @Test fun `codifica pacote do foot pod`() {
        // 10 km/h = 2,7778 m/s -> 711; 160 passos -> 80; 123,4 m -> 1234
        assertArrayEquals(b(0x06, 0xC7, 0x02, 80, 0xD2, 0x04, 0, 0), Rsc.encode(10 / 3.6, 160.0, 123.4))
    }

    @Test fun `relogio recupera a velocidade e a cadencia da bike`() {
        val e = BridgeEngine(Mode.BIKE, 1.0, false)
        val watch = CscReader()
        for (s in 0..120) {
            e.onSpeed(30.0, s * 1000L, 90.0)
            e.tick(s * 1000L)
            watch.update(Csc.encode(e.wheel, e.crank), s * 1000L)
        }
        assertEquals(30.0, watch.speedKmh(BridgeEngine.WATCH_WHEEL_MM), 0.1)
        assertEquals(90.0, watch.cadenceRpm, 0.5)
        assertEquals(1000.0, e.outputM, 0.5)
    }

    @Test fun `sem dados a velocidade enviada vai a zero`() {
        val e = BridgeEngine(Mode.TREADMILL, 1.0, false)
        e.onSpeed(10.0, 0); e.tick(0); e.tick(1000)
        assertTrue(e.outputMs > 0)
        e.tick(7000)
        assertEquals(0.0, e.outputMs, 0.0)
    }

    @Test fun `calibracao automatica usa a distancia da esteira`() {
        val e = BridgeEngine(Mode.TREADMILL, 1.0, true)
        var changed = false
        for (s in 0..400) {
            e.onSpeed(10.0, s * 1000L); e.tick(s * 1000L)
            changed = e.onEquipmentDistance((s * 10 / 3.6 * 1.05).toInt()) || changed
        }
        assertTrue(changed)
        assertEquals(1.05, e.factor, 0.005)
    }

    @Test fun `calibracao pelo painel recusa valores absurdos`() {
        assertEquals(1.05, BridgeEngine.factorFor(1050.0, 1000.0)!!, 1e-9)
        assertNull(BridgeEngine.factorFor(100.0, 50.0))
        assertNull(BridgeEngine.factorFor(5000.0, 1000.0))
    }
}
