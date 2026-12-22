package com.wbrcampos.treadmillbridge.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.wbrcampos.treadmillbridge.core.Protocol

/**
 * Conecta à esteira, descobre qual protocolo ela fala e recebe os dados.
 * Só escreve o pedido de leitura de status ([Protocol.query]); nunca comandos de controle.
 */
@SuppressLint("MissingPermission")
class EquipmentClient(
    private val context: Context,
    private val device: BluetoothDevice,
    private val name: String,
    private val listener: Listener,
) {
    interface Listener {
        /** Serviços encontrados, para diagnóstico. */
        fun onServices(report: String)
        fun onReady(protocol: Protocol)
        fun onData(protocol: Protocol, bytes: ByteArray)
        fun onLost()
        fun onUnsupported()
    }

    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var closed = false
    private var protocol: Protocol? = null
    private var writer: BluetoothGattCharacteristic? = null

    private val poll = object : Runnable {
        override fun run() {
            val g = gatt ?: return
            val c = writer ?: return
            val query = protocol?.query ?: return
            val type = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, query, type)
            else @Suppress("DEPRECATION") {
                c.writeType = type
                c.value = query
                g.writeCharacteristic(c)
            }
            handler.postDelayed(this, 1_000)
        }
    }

    fun connect() {
        gatt = device.connectGatt(
            context, false, callback, BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK, handler,
        )
        if (gatt == null) handler.post { lost() }
    }

    fun close() {
        closed = true
        handler.removeCallbacks(poll)
        gatt?.disconnect()
        gatt?.close()
        gatt = null
    }

    private fun lost() {
        if (closed) return
        close()
        listener.onLost()
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (closed) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (!g.discoverServices()) lost()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) lost()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (closed) return
            if (status != BluetoothGatt.GATT_SUCCESS) return lost()
            listener.onServices(g.services.joinToString("\n") { s ->
                "Serviço ${Uuids.short(s.uuid)}: " +
                    s.characteristics.joinToString { "${Uuids.short(it.uuid)}(${it.properties})" }
            })
            val map = g.services.groupBy { Uuids.short(it.uuid) }.mapValues { (_, list) ->
                list.flatMap { it.characteristics }.map { Uuids.short(it.uuid) }.toSet()
            }
            val match = Protocol.select(map, name)
            val service = match?.let { (_, ch) -> g.getService(Uuids.of(ch.service)) }
            val c = match?.let { (_, ch) -> service?.getCharacteristic(Uuids.of(ch.notify)) }
            val cccd = c?.getDescriptor(Uuids.CCCD)
            if (match == null || c == null || cccd == null) {
                close()
                listener.onUnsupported()
                return
            }
            g.setCharacteristicNotification(c, true)
            protocol = match.first
            writer = match.second.write?.let { service?.getCharacteristic(Uuids.of(it)) }
            val value = if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run { cccd.value = value; g.writeDescriptor(cccd) }
            }
            if (!ok) lost()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (closed) return
            val p = protocol
            if (status != BluetoothGatt.GATT_SUCCESS || p == null) return lost()
            listener.onReady(p)
            if (p.query != null) handler.post(poll)
        }

        @Deprecated("Usado até o Android 12")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33 && !closed) deliver(c.value?.copyOf())
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (!closed) deliver(value)
        }

        private fun deliver(value: ByteArray?) {
            val p = protocol
            if (p != null && value != null) listener.onData(p, value)
        }
    }
}
