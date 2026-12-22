package com.wbrcampos.treadmillbridge.ble

import java.util.UUID

object Uuids {
    private fun u(short: String): UUID = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
    val FTMS = u("1826")
    val TREADMILL_DATA = u("2acd")
    val CSC = u("1816")
    val CSC_MEASUREMENT = u("2a5b")
    val CSC_FEATURE = u("2a5c")
    val RSC = u("1814")
    val RSC_MEASUREMENT = u("2a53")
    val RSC_FEATURE = u("2a54")
    val SENSOR_LOCATION = u("2a5d")
    val CCCD = u("2902")
}
