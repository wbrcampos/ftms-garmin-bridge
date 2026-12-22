package com.wbrcampos.treadmillbridge.core

enum class Mode { TREADMILL, BIKE }

/** Recebe a velocidade do equipamento e produz o que vai para o relógio, uma vez por segundo. */
class BridgeEngine(val mode: Mode, var factor: Double, var autoCalibrate: Boolean) {
    companion object {
        /** Tamanho de roda que deve ser configurado no relógio (700x25c). */
        const val WATCH_WHEEL_MM = 2105
        const val STALE_MS = 5_000L
        const val MIN_CALIBRATION_M = 200.0
        const val AUTO_CALIBRATION_M = 1_000.0

        fun factorFor(panelM: Double, measuredM: Double): Double? {
            if (measuredM < MIN_CALIBRATION_M) return null
            return (panelM / measuredM).takeIf { it in 0.5..1.5 }
        }

        /** Estimativa: a esteira não informa cadência. Passos por minuto (dois pés). */
        fun estimateSteps(kmh: Double): Double {
            if (kmh < 0.5) return 0.0
            val table = listOf(0.5 to 50.0, 3.0 to 95.0, 5.0 to 115.0, 7.0 to 150.0, 10.0 to 165.0, 14.0 to 178.0, 20.0 to 195.0)
            val i = table.indexOfFirst { it.first >= kmh }
            if (i < 0) return table.last().second
            if (i == 0) return table[0].second
            val (x0, y0) = table[i - 1]
            val (x1, y1) = table[i]
            return y0 + (y1 - y0) * (kmh - x0) / (x1 - x0)
        }
    }

    private var speedKmh = 0.0
    private var lastDataMs = Long.MIN_VALUE / 2
    private var lastTickMs: Long? = null
    private var equipmentStartM: Int? = null
    private var equipmentLastM = 0
    private var autoRawM = 0.0

    var cadenceRpm = 0.0
        private set
    /** Distância sem correção desde a última vez que a contagem foi zerada. */
    var measuredM = 0.0
        private set
    /** Distância corrigida e acumulada, enviada ao relógio. */
    var outputM = 0.0
        private set
    var outputMs = 0.0
        private set
    val wheel = Rotor()
    val crank = Rotor()

    fun onSpeed(kmh: Double, nowMs: Long, cadence: Double = 0.0) {
        speedKmh = kmh.coerceIn(0.0, 120.0)
        cadenceRpm = cadence
        lastDataMs = nowMs
    }

    /** Devolve true quando a calibração automática mudou o fator. */
    fun onEquipmentDistance(meters: Int): Boolean {
        val start = equipmentStartM
        if (start == null || meters < equipmentLastM) {
            equipmentStartM = meters; equipmentLastM = meters; autoRawM = 0.0
            return false
        }
        equipmentLastM = meters
        val delta = (meters - start).toDouble()
        if (delta < AUTO_CALIBRATION_M || autoRawM <= 0) return false
        val ratio = delta / autoRawM
        equipmentStartM = meters; autoRawM = 0.0
        // Diferença maior que 10% indica leitura errada, não calibração.
        if (!autoCalibrate || ratio !in 0.9..1.1) return false
        factor = ratio
        return true
    }

    fun onDisconnected() {
        speedKmh = 0.0
        cadenceRpm = 0.0
        equipmentStartM = null
        autoRawM = 0.0
    }

    fun resetMeasured() { measuredM = 0.0 }

    fun tick(nowMs: Long) {
        val dt = lastTickMs?.let { ((nowMs - it) / 1000.0).coerceIn(0.0, 5.0) } ?: 0.0
        lastTickMs = nowMs
        if (nowMs - lastDataMs > STALE_MS) { speedKmh = 0.0; cadenceRpm = 0.0 }
        val rawMs = speedKmh / 3.6
        measuredM += rawMs * dt
        autoRawM += rawMs * dt
        outputMs = rawMs * factor
        outputM += outputMs * dt
        wheel.advance(outputMs / (WATCH_WHEEL_MM / 1000.0), dt, nowMs)
        crank.advance(cadenceRpm / 60, dt, nowMs)
    }
}
