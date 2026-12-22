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

private fun ByteArray.u(i: Int) = this[i].toInt() and 0xFF
private fun ByteArray.be24(i: Int) = (u(i) shl 16) or (u(i + 1) shl 8) or u(i + 2)
private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

/** O que uma esteira informou em um pacote. Campos ausentes ficam null. */
data class Reading(
    val speedKmh: Double? = null,
    val distanceM: Int? = null,
    val inclinePct: Double? = null,
    /** Contador acumulado de passos. */
    val steps: Int? = null,
    val stepsPerMin: Double? = null,
)

/**
 * Formas de ler uma esteira. UUIDs na forma curta de 16 bits.
 * [query] é um pedido de leitura de status, nunca um comando de controle.
 */
enum class Protocol(
    val label: String,
    val channels: List<Channel>,
    val query: ByteArray? = null,
) {
    FTMS("FTMS (padrão)", listOf(Channel("1826", "2acd"))) {
        override fun parse(b: ByteArray): Reading? {
            val r = Reader(b)
            val flags = r.uint(2)?.toInt() ?: return null
            fun has(bit: Int) = flags and (1 shl bit) != 0
            // O bit 0 é invertido: 0 significa que a velocidade instantânea está presente.
            val speed = if (!has(0)) (r.uint(2) ?: return null) / 100.0 else null
            if (has(1)) r.uint(2) // velocidade média
            val distance = if (has(2)) r.uint(3)?.toInt() else null
            val incline = if (has(3)) r.sint16()?.takeIf { it != 0x7FFF }?.let { it / 10.0 } else null
            return Reading(speed, distance, incline)
        }
    },

    WALKING_PAD(
        "WalkingPad / KingSmith", listOf(Channel("fe00", "fe01", "fe02")),
        bytes(0xF7, 0xA2, 0x00, 0x00, 0xA2, 0xFD),
    ) {
        override fun parse(b: ByteArray): Reading? {
            if (b.size < 14 || b.u(0) != 0xF8 || b.u(1) != 0xA2) return null
            return Reading(b.u(3) / 10.0, b.be24(8) * 10, steps = b.be24(11))
        }
    },

    FITSHOW(
        "FitShow",
        listOf(Channel("fff0", "fff1", "fff2"), Channel("ffe0", "ffe4", "ffe1"), Channel("ffe5", "ffe4", "ffe1")),
        bytes(0x02, 0x51, 0x51, 0x03),
    ) {
        override fun parse(b: ByteArray): Reading? {
            if (b.size < 5 || b.u(0) != 0x02 || b.u(b.size - 1) != 0x03 || b.u(1) != 0x51) return null
            var check = 0
            for (i in 1 until b.size - 2) check = check xor b.u(i)
            if (check != b.u(b.size - 2)) return null
            // Só o status 3 (em movimento) traz velocidade válida.
            if (b.u(2) != 3) return Reading(0.0)
            if (b.size < 16) return null
            val steps = b.u(11) or (b.u(12) shl 8)
            return Reading(b.u(3) / 10.0, inclinePct = b[4].toDouble(), steps = steps.takeIf { it > 0 })
        }
    },

    RSC("Sensor de corrida", listOf(Channel("1814", "2a53"))) {
        override fun parse(b: ByteArray): Reading? {
            val r = Reader(b)
            val flags = r.uint(1)?.toInt() ?: return null
            val speed = r.uint(2) ?: return null
            val cadence = r.uint(1) ?: return null
            if (flags and 1 != 0) r.uint(2) // comprimento da passada
            val distance = if (flags and 2 != 0) r.uint(4)?.let { (it / 10).toInt() } else null
            return Reading(speed / 256.0 * 3.6, distance, stepsPerMin = (cadence * 2.0).takeIf { it > 0 })
        }
    };

    data class Channel(val service: String, val notify: String, val write: String? = null)

    abstract fun parse(b: ByteArray): Reading?

    companion object {
        /** Serviços que, no anúncio Bluetooth, sugerem uma esteira. */
        val advertised: Set<String> = entries.flatMap { p -> p.channels.map { it.service } }.toSet()

        /** Escolhe o protocolo pelos serviços encontrados: serviço -> características. */
        fun select(services: Map<String, Set<String>>, name: String): Pair<Protocol, Channel>? {
            // Módulos FitShow (nome "FS-…") também expõem RSC, mas só para cadência.
            val fitShow = name.startsWith("FS-", ignoreCase = true)
            val order = if (fitShow) listOf(FTMS, FITSHOW, WALKING_PAD, RSC) else listOf(FTMS, WALKING_PAD, RSC, FITSHOW)
            for (p in order) for (c in p.channels) {
                val found = services[c.service] ?: continue
                if (c.notify in found && (c.write == null || c.write in found)) return p to c
            }
            return null
        }
    }
}

/** Transforma o contador de passos da esteira em passos por minuto. */
class StepRate {
    private val samples = ArrayDeque<Pair<Long, Int>>()

    fun update(steps: Int, nowMs: Long): Double? {
        if (samples.isNotEmpty() && (steps < samples.last().second || nowMs - samples.last().first > 5_000)) samples.clear()
        samples.addLast(nowMs to steps)
        while (samples.size > 2 && nowMs - samples.first().first > 12_000) samples.removeFirst()
        val span = nowMs - samples.first().first
        if (span < 6_000) return null
        return ((steps - samples.first().second) * 60_000.0 / span).takeIf { it in 1.0..260.0 }
    }

    fun reset() = samples.clear()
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

/** Treadmill Data (0x2ACD): o que uma esteira FTMS envia. */
object FtmsOut {
    /** Distância total e inclinação; nenhum ajuste remoto. */
    val FEATURE = le(0b1100, 4) + le(0, 4)
    /** Dados de anúncio: disponível, tipo esteira. */
    val SERVICE_DATA = bytes(0x01, 0x01, 0x00)

    fun encode(speedMs: Double, distanceM: Double, inclinePct: Double): ByteArray =
        le(0b1100, 2) +
            le(Math.round(speedMs * 360).coerceIn(0, 0xFFFF), 2) +
            le(Math.round(distanceM) and 0xFFFFFF, 3) +
            le(Math.round(inclinePct * 10) and 0xFFFF, 2) +
            le(0x7FFF, 2) // ângulo da rampa não disponível
}
