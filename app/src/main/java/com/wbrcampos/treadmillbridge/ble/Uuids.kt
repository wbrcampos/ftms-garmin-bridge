package com.wbrcampos.treadmillbridge.ble

import java.util.UUID

object Uuids {
    private const val BASE = "-0000-1000-8000-00805f9b34fb"
    fun of(short: String): UUID = UUID.fromString("0000$short$BASE")
    /** Forma curta de 16 bits, ou o UUID completo quando não é padrão. */
    fun short(uuid: UUID): String {
        val s = uuid.toString()
        return if (s.startsWith("0000") && s.endsWith(BASE)) s.substring(4, 8) else s
    }
    val FTMS = of("1826")
    val TREADMILL_DATA = of("2acd")
    val FTMS_FEATURE = of("2acc")
    val RSC = of("1814")
    val RSC_MEASUREMENT = of("2a53")
    val RSC_FEATURE = of("2a54")
    val SENSOR_LOCATION = of("2a5d")
    val CCCD = of("2902")
}
