package com.wbrcampos.treadmillbridge.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.UUID

/**
 * Conecta à esteira ou ao sensor da bike e apenas assina as notificações.
 * Nunca escreve comandos no equipamento.
 */
@SuppressLint("MissingPermission")
class EquipmentClient(
    private val context: Context,
    private val device: BluetoothDevice,
    private val service: UUID,
    private val characteristic: UUID,
    private val listener: Listener,
) {
    interface Listener {
        fun onReady()
        fun onData(bytes: ByteArray)
        fun onLost()
        fun onUnsupported()
    }

    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var closed = false

    fun connect() {
        gatt = device.connectGatt(
            context, false, callback, BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK, handler,
        )
        if (gatt == null) handler.post { lost() }
    }

    fun close() {
        closed = true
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
            val c = g.getService(service)?.getCharacteristic(characteristic)
            val cccd = c?.getDescriptor(Uuids.CCCD)
            if (c == null || cccd == null) {
                close()
                listener.onUnsupported()
                return
            }
            g.setCharacteristicNotification(c, true)
            val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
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
            if (status == BluetoothGatt.GATT_SUCCESS) listener.onReady() else lost()
        }

        @Deprecated("Usado até o Android 12")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33 && !closed) c.value?.let { listener.onData(it.copyOf()) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (!closed) listener.onData(value)
        }
    }
}
