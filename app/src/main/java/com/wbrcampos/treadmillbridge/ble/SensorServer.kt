package com.wbrcampos.treadmillbridge.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.wbrcampos.treadmillbridge.core.Csc
import com.wbrcampos.treadmillbridge.core.Mode
import com.wbrcampos.treadmillbridge.core.Rsc

/** Faz o celular aparecer para o relógio como foot pod (RSC) ou sensor de bike (CSC). */
@SuppressLint("MissingPermission")
class SensorServer(
    private val context: Context,
    mode: Mode,
    withCrank: Boolean,
    private val listener: Listener,
) {
    interface Listener {
        fun onAdvertising()
        fun onSubscribers(count: Int)
        fun onServerError(message: String)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val run = mode == Mode.TREADMILL
    private val serviceUuid = if (run) Uuids.RSC else Uuids.CSC
    private val feature = if (run) Rsc.FEATURE else Csc.feature(withCrank)
    private var server: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var closed = false
    private val subscribers = LinkedHashMap<String, BluetoothDevice>()

    private val measurement = BluetoothGattCharacteristic(
        if (run) Uuids.RSC_MEASUREMENT else Uuids.CSC_MEASUREMENT,
        BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0,
    ).apply {
        addDescriptor(
            BluetoothGattDescriptor(
                Uuids.CCCD,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            )
        )
    }

    fun start() {
        val adv = manager.adapter?.bluetoothLeAdvertiser
            ?: return listener.onServerError("Este celular não consegue se anunciar como sensor Bluetooth.")
        advertiser = adv
        val s = manager.openGattServer(context, callback)
            ?: return listener.onServerError("Não foi possível abrir o sensor virtual. Desligue e ligue o Bluetooth.")
        server = s
        val service = BluetoothGattService(serviceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(measurement)
        for (uuid in listOf(if (run) Uuids.RSC_FEATURE else Uuids.CSC_FEATURE, Uuids.SENSOR_LOCATION)) {
            service.addCharacteristic(
                BluetoothGattCharacteristic(
                    uuid, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ,
                )
            )
        }
        if (!s.addService(service)) listener.onServerError("Falha ao criar o sensor virtual.")
    }

    fun stop() {
        closed = true
        runCatching { advertiser?.stopAdvertising(advCallback) }
        runCatching {
            subscribers.values.forEach { server?.cancelConnection(it) }
            server?.close()
        }
        subscribers.clear()
        server = null
    }

    fun send(bytes: ByteArray) {
        val s = server ?: return
        for (d in subscribers.values) {
            if (Build.VERSION.SDK_INT >= 33) {
                s.notifyCharacteristicChanged(d, measurement, false, bytes)
            } else {
                @Suppress("DEPRECATION")
                run { measurement.value = bytes; s.notifyCharacteristicChanged(d, measurement, false) }
            }
        }
    }

    private fun advertise(includeName: Boolean) {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(serviceUuid)).build()
        val response = AdvertiseData.Builder().setIncludeDeviceName(includeName).build()
        named = includeName
        advertiser?.startAdvertising(settings, data, response, advCallback)
    }

    private var named = true
    private val advCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settings: AdvertiseSettings) {
            handler.post { if (!closed) listener.onAdvertising() }
        }

        override fun onStartFailure(errorCode: Int) {
            handler.post {
                when {
                    closed || errorCode == ADVERTISE_FAILED_ALREADY_STARTED -> Unit
                    // Nome do celular longo demais para o anúncio: tenta sem ele.
                    errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && named -> advertise(false)
                    else -> listener.onServerError("O anúncio Bluetooth falhou (código $errorCode).")
                }
            }
        }
    }

    private fun setSubscribed(device: BluetoothDevice, on: Boolean) {
        val changed = if (on) subscribers.put(device.address, device) == null
        else subscribers.remove(device.address) != null
        if (changed) listener.onSubscribers(subscribers.size)
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            handler.post {
                if (closed) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) advertise(true)
                else listener.onServerError("Falha ao criar o sensor virtual (código $status).")
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                handler.post { if (!closed) setSubscribed(device, false) }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, c: BluetoothGattCharacteristic,
        ) {
            val value = when (c.uuid) {
                Uuids.RSC_FEATURE, Uuids.CSC_FEATURE -> feature
                // 2 = dentro do tênis; 12 = roda traseira
                Uuids.SENSOR_LOCATION -> byteArrayOf(if (run) 2 else 12)
                else -> null
            }
            respond(device, requestId, offset, value)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, d: BluetoothGattDescriptor,
        ) {
            handler.post {
                val on = subscribers.containsKey(device.address)
                respond(device, requestId, offset, byteArrayOf(if (on) 1 else 0, 0))
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, d: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            handler.post {
                if (closed) return@post
                if (responseNeeded) {
                    server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
                if (d.uuid == Uuids.CCCD) {
                    setSubscribed(device, value != null && value.isNotEmpty() && value[0].toInt() and 1 != 0)
                }
            }
        }
    }

    private fun respond(device: BluetoothDevice, id: Int, offset: Int, value: ByteArray?) {
        when {
            value == null -> server?.sendResponse(device, id, BluetoothGatt.GATT_READ_NOT_PERMITTED, 0, null)
            offset > value.size -> server?.sendResponse(device, id, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            else -> server?.sendResponse(
                device, id, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size),
            )
        }
    }
}
