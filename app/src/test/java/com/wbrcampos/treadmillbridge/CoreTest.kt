package com.wbrcampos.treadmillbridge

import com.wbrcampos.treadmillbridge.core.*
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun `FTMS le velocidade distancia e inclinacao`() {
        val d = Protocol.FTMS.parse(b(0x0C, 0, 0xE8, 0x03, 0xDC, 0x05, 0, 12, 0, 0, 0))!!
        assertEquals(10.0, d.speedKmh!!, 1e-9)
        assertEquals(1500, d.distanceM)
        assertEquals(1.2, d.inclinePct!!, 1e-9)
    }

    @Test fun `FTMS pula velocidade media antes da distancia`() {
        assertEquals(100, Protocol.FTMS.parse(b(0x06, 0, 0xE8, 0x03, 0x20, 0x03, 100, 0, 0))!!.distanceM)
    }

    @Test fun `FTMS aceita pacote complementar sem velocidade`() {
        val d = Protocol.FTMS.parse(b(0x05, 0, 100, 0, 0))!!
        assertNull(d.speedKmh)
        assertEquals(100, d.distanceM)
    }

    @Test fun `pacotes truncados ou estranhos nao quebram nenhum protocolo`() {
        for (p in Protocol.entries) for (n in 0..20) for (fill in listOf(0, 2, 0x51, 0xF8, 0xFF)) {
            p.parse(ByteArray(n) { fill.toByte() })
        }
        assertNull(Protocol.FTMS.parse(b(0, 0, 1)))
    }

    @Test fun `WalkingPad le velocidade distancia e passos`() {
        // 4,5 km/h; 1,23 km; 1500 passos
        val d = Protocol.WALKING_PAD.parse(
            b(0xF8, 0xA2, 1, 45, 1, 0, 3, 0, 0, 0, 123, 0, 0x05, 0xDC, 135, 0, 0, 0, 0, 0xFD)
        )!!
        assertEquals(4.5, d.speedKmh!!, 1e-9)
        assertEquals(1230, d.distanceM)
        assertEquals(1500, d.steps)
    }

    private fun fitShow(vararg body: Int): ByteArray {
        var x = 0
        body.forEach { x = x xor it }
        return b(0x02, *body, x, 0x03)
    }

    @Test fun `FitShow le velocidade inclinacao e passos em movimento`() {
        val d = Protocol.FITSHOW.parse(fitShow(0x51, 3, 85, 2, 60, 0, 1, 0, 10, 0, 0xF4, 0x01, 0, 0))!!
        assertEquals(8.5, d.speedKmh!!, 1e-9)
        assertEquals(2.0, d.inclinePct!!, 1e-9)
        assertEquals(500, d.steps)
    }

    @Test fun `FitShow parada zera e verificacao errada descarta`() {
        assertEquals(0.0, Protocol.FITSHOW.parse(fitShow(0x51, 0))!!.speedKmh!!, 0.0)
        assertNull(Protocol.FITSHOW.parse(b(0x02, 0x51, 0, 0x00, 0x03)))
        assertArrayEquals(fitShow(0x51), Protocol.FITSHOW.query)
    }

    @Test fun `foot pod codificado e lido de volta`() {
        val packet = Rsc.encode(10 / 3.6, 160.0, 123.4)
        assertArrayEquals(b(0x06, 0xC7, 0x02, 80, 0xD2, 0x04, 0, 0), packet)
        val d = Protocol.RSC.parse(packet)!!
        assertEquals(10.0, d.speedKmh!!, 0.01)
        assertEquals(160.0, d.stepsPerMin!!, 0.0)
        assertEquals(123, d.distanceM)
    }

    @Test fun `esteira virtual FTMS codificada e lida de volta`() {
        val d = Protocol.FTMS.parse(FtmsOut.encode(12 / 3.6, 70_000.0, -1.5))!!
        assertEquals(12.0, d.speedKmh!!, 1e-9)
        assertEquals(70_000, d.distanceM)
        assertEquals(-1.5, d.inclinePct!!, 1e-9)
    }

    @Test fun `escolhe o protocolo pelos servicos`() {
        val fit = "fff0" to setOf("fff1", "fff2")
        val rsc = "1814" to setOf("2a53")
        assertEquals(Protocol.FTMS, Protocol.select(mapOf(fit, "1826" to setOf("2acd")), "FS-1")!!.first)
        assertEquals(Protocol.FITSHOW, Protocol.select(mapOf(fit, rsc), "FS-1234")!!.first)
        assertEquals(Protocol.RSC, Protocol.select(mapOf(fit, rsc), "Runn")!!.first)
        assertEquals(Protocol.WALKING_PAD, Protocol.select(mapOf("fe00" to setOf("fe01", "fe02")), "WalkingPad")!!.first)
        // Bicicleta FTMS não é esteira.
        assertNull(Protocol.select(mapOf("1826" to setOf("2ad2")), "Bike"))
    }

    @Test fun `contador de passos vira cadencia`() {
        val r = StepRate()
        var last: Double? = null
        for (s in 0..20) last = r.update(s * 2, s * 1000L)
        assertEquals(120.0, last!!, 0.1)
        assertNull(r.update(0, 21_000)) // esteira zerada
    }

    @Test fun `distancia acumulada e corte sem dados`() {
        val e = BridgeEngine(1.0, false)
        for (s in 0..360) { e.onSpeed(10.0, s * 1000L); e.tick(s * 1000L) }
        assertEquals(1000.0, e.outputM, 0.5)
        e.tick(367_000)
        assertEquals(0.0, e.outputMs, 0.0)
    }

    @Test fun `calibracao automatica usa a distancia da esteira`() {
        val e = BridgeEngine(1.0, true)
        var changed = false
        for (s in 0..400) {
            e.onSpeed(10.0, s * 1000L); e.tick(s * 1000L)
            changed = e.onEquipmentDistance((s * 10 / 3.6 * 1.05).toInt()) || changed
        }
        assertTrue(changed)
        assertEquals(1.05, e.factor, 0.005)
    }

    @Test fun `calibracao pelo painel recusa valores absurdos e aceita milhas`() {
        assertEquals(1.609, BridgeEngine.factorFor(1609.0, 1000.0)!!, 1e-9)
        assertNull(BridgeEngine.factorFor(100.0, 50.0))
        assertNull(BridgeEngine.factorFor(5000.0, 1000.0))
    }
}
