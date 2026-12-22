package com.wbrcampos.treadmillbridge.core

/** Leitor little-endian que devolve null quando o pacote acaba antes da hora. */
private class Reader(private val b: ByteArray) {
    private var pos = 0
    fun uint(bytes: Int): Long? {
        if (pos + bytes > b.size) return null
        var v = 0L
        for (i in 0 until bytes) v = v or ((b[pos + i].toLong() and 0xFF) shl (8 * i))
        pos += bytes
        return v
    }
    fun sint16(): Int? = uint(2)?.toInt()?.toShort()?.toInt()
}

private fun le(value: Long, bytes: Int) =
    ByteArray(bytes) { ((value shr (8 * it)) and 0xFF).toByte() }

data class TreadmillData(
    /** null quando a esteira divide os dados em mais de um pacote e este não traz velocidade. */
    val speedKmh: Double?,
    val distanceM: Int?,
    val inclinePct: Double?,
)

/** Característica Treadmill Data (0x2ACD) do serviço FTMS. */
object Ftms {
    fun parse(bytes: ByteArray): TreadmillData? {
        val r = Reader(bytes)
        val flags = r.uint(2)?.toInt() ?: return null
        fun has(bit: Int) = flags and (1 shl bit) != 0
        // O bit 0 é invertido: 0 significa que a velocidade instantânea está presente.
        val speed = if (!has(0)) (r.uint(2) ?: return null) / 100.0 else null
        if (has(1)) r.uint(2) // velocidade média
        val distance = if (has(2)) r.uint(3)?.toInt() else null
        val incline = if (has(3)) r.sint16()?.takeIf { it != 0x7FFF }?.let { it / 10.0 } else null
        return TreadmillData(speed, distance, incline)
    }
}

/** Interpreta CSC Measurement (0x2A5B): velocidade e cadência a partir das voltas acumuladas. */
class CscReader {
    private class Counter(private val revMask: Long) {
        private var revs = -1L
        private var time = 0L
        private var changedAt = 0L
        var rps = 0.0
            private set

        fun update(newRevs: Long, newTime: Long, nowMs: Long, maxRps: Double) {
            // O relógio do sensor dá a volta a cada 64 s; após pausa longa, recomeça a contagem.
            if (revs < 0 || nowMs - changedAt > 60_000) {
                if (newRevs != revs) { if (revs >= 0) rps = 0.0; changedAt = nowMs }
                revs = newRevs; time = newTime
                return
            }
            val dRevs = (newRevs - revs) and revMask
            val dTime = (newTime - time) and 0xFFFF
            if (dRevs == 0L) {
                if (nowMs - changedAt > 3_000) rps = 0.0
                return
            }
            if (dTime == 0L) return
            val candidate = dRevs * 1024.0 / dTime
            rps = if (candidate <= maxRps) candidate else 0.0 // contador reiniciado
            revs = newRevs; time = newTime; changedAt = nowMs
        }
    }

    private val wheel = Counter(0xFFFFFFFFL)
    private val crank = Counter(0xFFFFL)
    var hasWheel = false
        private set
    var hasCrank = false
        private set

    fun update(bytes: ByteArray, nowMs: Long): Boolean {
        val r = Reader(bytes)
        val flags = r.uint(1)?.toInt() ?: return false
        if (flags and 1 != 0) {
            val revs = r.uint(4) ?: return false
            val time = r.uint(2) ?: return false
            hasWheel = true
            wheel.update(revs, time, nowMs, 25.0)
        }
        if (flags and 2 != 0) {
            val revs = r.uint(2) ?: return false
            val time = r.uint(2) ?: return false
            hasCrank = true
            crank.update(revs, time, nowMs, 4.0)
        }
        return true
    }

    fun speedKmh(wheelMm: Int): Double = wheel.rps * wheelMm / 1000.0 * 3.6
    val cadenceRpm: Double get() = crank.rps * 60
}

/** RSC Measurement (0x2A53): o que um foot pod envia ao relógio. */
object Rsc {
    /** Bit 1: distância total; bit 2: indica caminhada/corrida. */
    val FEATURE = le(0b110, 2)

    fun encode(speedMs: Double, stepsPerMin: Double, distanceM: Double): ByteArray {
        val running = speedMs * 3.6 >= 7.0
        val flags = 0b010 or if (running) 0b100 else 0
        return byteArrayOf(flags.toByte()) +
            le(Math.round(speedMs * 256).coerceIn(0, 0xFFFF), 2) +
            // Foot pods informam passadas de um pé só, ou seja, metade dos passos.
            le(Math.round(stepsPerMin / 2).coerceIn(0, 0xFF), 1) +
            le(Math.round(distanceM * 10) and 0xFFFFFFFFL, 4)
    }
}

object Csc {
    /** Bit 0: voltas da roda; bit 1: voltas do pedivela. */
    fun feature(crank: Boolean) = le(if (crank) 0b11 else 0b01, 2)

    fun encode(wheel: Rotor, crank: Rotor?): ByteArray {
        val flags = if (crank != null) 0b11 else 0b01
        var out = byteArrayOf(flags.toByte()) +
            le(wheel.revs and 0xFFFFFFFFL, 4) + le(wheel.eventTime1024, 2)
        if (crank != null) out += le(crank.revs and 0xFFFF, 2) + le(crank.eventTime1024, 2)
        return out
    }
}

/** Gera voltas inteiras e o instante exato da última volta a partir de uma velocidade de giro. */
class Rotor {
    private var phase = 0.0
    private var eventMs = 0.0
    var revs = 0L
        private set
    val eventTime1024: Long get() = Math.round(eventMs * 1.024) and 0xFFFF

    fun advance(revsPerSec: Double, dtSec: Double, nowMs: Long) {
        if (revsPerSec <= 0 || dtSec <= 0) return
        phase += revsPerSec * dtSec
        val whole = Math.floor(phase)
        if (whole >= 1) {
            phase -= whole
            revs += whole.toLong()
            eventMs = nowMs - phase / revsPerSec * 1000
        }
    }
}
