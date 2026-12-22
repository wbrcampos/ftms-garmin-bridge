package com.wbrcampos.treadmillbridge

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelUuid
import android.os.SystemClock
import com.wbrcampos.treadmillbridge.ble.EquipmentClient
import com.wbrcampos.treadmillbridge.ble.SensorServer
import com.wbrcampos.treadmillbridge.ble.Uuids
import com.wbrcampos.treadmillbridge.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class BridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Alerts.createChannels(this)
        Bridge.init(this)
    }
}

enum class Step { MODE, SCAN, VALIDATE, WATCH }
enum class Link { OFF, CONNECTING, WAITING, CONNECTED, LOST }

data class Found(val device: BluetoothDevice, val name: String, val rssi: Int, val compatible: Boolean)

data class BridgeState(
    val step: Step = Step.MODE,
    val mode: Mode = Mode.TREADMILL,
    val scanning: Boolean = false,
    val found: List<Found> = emptyList(),
    val equipment: Link = Link.OFF,
    val equipmentName: String = "",
    val simulated: Boolean = false,
    val watch: Link = Link.OFF,
    val receiving: Boolean = false,
    val rawKmh: Double = 0.0,
    val outKmh: Double = 0.0,
    val measuredM: Double = 0.0,
    val outputM: Double = 0.0,
    val equipmentM: Int? = null,
    val inclinePct: Double? = null,
    val cadence: Double = 0.0,
    val factor: Double = 1.0,
    val autoCalibrate: Boolean = true,
    val wheelMm: Int = 2105,
    val message: String? = null,
)

/** Coordena equipamento, cálculo e relógio. Tudo roda na thread principal. */
@SuppressLint("MissingPermission", "StaticFieldLeak")
object Bridge {
    private lateinit var app: Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(BridgeState())
    val state = _state.asStateFlow()

    private var device: BluetoothDevice? = null
    private var client: EquipmentClient? = null
    private var server: SensorServer? = null
    private var engine: BridgeEngine? = null
    private var csc = CscReader()
    private var serverHasCrank = false
    private var lastPacketMs = 0L
    private var tickJob: Job? = null
    private var retryJob: Job? = null
    private var scanJob: Job? = null

    private val prefs by lazy { app.getSharedPreferences("bridge", Context.MODE_PRIVATE) }
    private val adapter: BluetoothAdapter?
        get() = app.getSystemService(BluetoothManager::class.java)?.adapter
    val bluetoothOn: Boolean get() = adapter?.isEnabled == true
    private fun now() = SystemClock.elapsedRealtime()

    fun init(application: Application) {
        app = application
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) =
                onBluetoothState(i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1))
        }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    fun clearMessage() = _state.update { it.copy(message = null) }
    private fun message(text: String) = _state.update { it.copy(message = text) }

    // ---------- 1. Modo ----------

    fun chooseMode(mode: Mode) {
        stop()
        _state.value = BridgeState(
            step = Step.SCAN, mode = mode,
            factor = prefs.getFloat("factor_$mode", 1f).toDouble(),
            autoCalibrate = mode == Mode.TREADMILL && prefs.getBoolean("auto", true),
            wheelMm = prefs.getInt("wheel", 2105),
        )
    }

    fun backToModes() = stop()

    // ---------- 2. Busca ----------

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val wanted = ParcelUuid(if (state.value.mode == Mode.TREADMILL) Uuids.FTMS else Uuids.CSC)
            val record = result.scanRecord
            val compatible = record?.serviceUuids?.contains(wanted) == true ||
                record?.serviceData?.containsKey(wanted) == true
            val name = record?.deviceName ?: result.device.name
            if (name == null && !compatible) return
            _state.update { s ->
                val old = s.found.find { it.device.address == result.device.address }
                val item = Found(
                    result.device, name ?: old?.name ?: "Sem nome", result.rssi,
                    compatible || old?.compatible == true,
                )
                val list = if (old == null) s.found + item else s.found.map { if (it === old) item else it }
                s.copy(found = list.sortedByDescending { it.compatible })
            }
        }

        override fun onScanFailed(errorCode: Int) {
            stopScan()
            message("A busca falhou (código $errorCode). Aguarde 30 segundos e tente de novo.")
        }
    }

    fun startScan() {
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            ?: return message("Ligue o Bluetooth para buscar o equipamento.")
        stopScan()
        _state.update { it.copy(scanning = true, found = emptyList(), message = null) }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
        scanJob = scope.launch { delay(20_000); stopScan() }
    }

    fun stopScan() {
        scanJob?.cancel(); scanJob = null
        if (state.value.scanning) {
            runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
            _state.update { it.copy(scanning = false) }
        }
    }

    // ---------- 3. Equipamento ----------

    fun connect(found: Found) {
        stopScan()
        device = found.device
        begin(found.name, simulated = false)
        openClient()
    }

    /** Velocidade fictícia para testar a ligação com o relógio sem o equipamento. */
    fun simulate() {
        stopScan()
        begin("Simulação", simulated = true)
        _state.update { it.copy(equipment = Link.CONNECTED) }
    }

    private fun begin(name: String, simulated: Boolean) {
        val s = state.value
        csc = CscReader()
        lastPacketMs = 0
        engine = BridgeEngine(s.mode, if (simulated) 1.0 else s.factor, s.autoCalibrate && !simulated)
        _state.update {
            it.copy(
                step = Step.VALIDATE, equipmentName = name, simulated = simulated,
                equipment = Link.CONNECTING, message = null,
            )
        }
        BridgeService.start(app)
        tickJob?.cancel()
        tickJob = scope.launch { while (isActive) { tick(); delay(1_000) } }
    }

    private fun openClient() {
        val d = device ?: return
        val run = state.value.mode == Mode.TREADMILL
        client?.close()
        client = EquipmentClient(
            app, d,
            if (run) Uuids.FTMS else Uuids.CSC,
            if (run) Uuids.TREADMILL_DATA else Uuids.CSC_MEASUREMENT,
            equipmentListener,
        ).also { it.connect() }
    }

    private val equipmentListener = object : EquipmentClient.Listener {
        override fun onReady() {
            Alerts.clearLost(app)
            _state.update { it.copy(equipment = Link.CONNECTED) }
        }

        override fun onData(bytes: ByteArray) {
            val e = engine ?: return
            val t = now()
            if (state.value.mode == Mode.TREADMILL) {
                val data = Ftms.parse(bytes) ?: return
                data.speedKmh?.let { e.onSpeed(it, t); lastPacketMs = t }
                data.distanceM?.let { if (e.onEquipmentDistance(it)) saveFactor(e.factor) }
                _state.update {
                    it.copy(
                        rawKmh = data.speedKmh ?: it.rawKmh,
                        equipmentM = data.distanceM ?: it.equipmentM,
                        inclinePct = data.inclinePct ?: it.inclinePct,
                    )
                }
            } else {
                if (!csc.update(bytes, t)) return
                lastPacketMs = t
                val kmh = csc.speedKmh(state.value.wheelMm)
                e.onSpeed(kmh, t, csc.cadenceRpm)
                _state.update { it.copy(rawKmh = kmh) }
            }
        }

        override fun onLost() {
            engine?.onDisconnected()
            csc = CscReader()
            // Só alerta quando havia conexão de fato, não a cada nova tentativa.
            if (state.value.equipment == Link.CONNECTED) {
                Alerts.lost(app, "Conexão com ${state.value.equipmentName} perdida", "Tentando reconectar…")
            }
            _state.update { it.copy(equipment = Link.LOST, rawKmh = 0.0) }
            retryJob?.cancel()
            retryJob = scope.launch { delay(3_000); if (bluetoothOn) openClient() }
        }

        override fun onUnsupported() {
            val run = state.value.mode == Mode.TREADMILL
            val mode = state.value.mode
            chooseMode(mode)
            message(
                if (run) "Este aparelho não envia dados de esteira no padrão FTMS."
                else "Este aparelho não é um sensor de velocidade no padrão CSC."
            )
        }
    }

    // ---------- 4. Relógio ----------

    fun goTo(step: Step) = _state.update { it.copy(step = step) }

    fun startWatch() {
        goTo(Step.WATCH)
        if (server == null) openServer()
    }

    private fun openServer() {
        if (!bluetoothOn) return message("Ligue o Bluetooth para conectar o relógio.")
        serverHasCrank = csc.hasCrank || state.value.simulated
        _state.update { it.copy(watch = Link.CONNECTING, message = null) }
        server = SensorServer(app, state.value.mode, serverHasCrank, watchListener).also { it.start() }
    }

    private val watchListener = object : SensorServer.Listener {
        override fun onAdvertising() =
            _state.update { if (it.watch == Link.CONNECTING) it.copy(watch = Link.WAITING) else it }

        override fun onSubscribers(count: Int) {
            if (count > 0) {
                _state.update { it.copy(watch = Link.CONNECTED) }
            } else {
                _state.update { it.copy(watch = Link.LOST) }
                Alerts.lost(app, "Relógio desconectado", "O sensor continua visível para ele reconectar.")
            }
        }

        override fun onServerError(message: String) {
            server?.stop(); server = null
            _state.update { it.copy(watch = Link.OFF, message = message) }
        }
    }

    // ---------- Ciclo de 1 segundo ----------

    private fun tick() {
        val e = engine ?: return
        val t = now()
        if (state.value.simulated) {
            val run = state.value.mode == Mode.TREADMILL
            val kmh = if (run) 10.0 else 28.0
            e.onSpeed(kmh, t, 85.0)
            lastPacketMs = t
            _state.update { it.copy(rawKmh = kmh) }
        }
        e.tick(t)
        val cadence = if (e.mode == Mode.TREADMILL) BridgeEngine.estimateSteps(e.outputMs * 3.6) else e.cadenceRpm
        server?.send(
            if (e.mode == Mode.TREADMILL) Rsc.encode(e.outputMs, cadence, e.outputM)
            else Csc.encode(e.wheel, if (serverHasCrank) e.crank else null)
        )
        val fresh = lastPacketMs > 0 && t - lastPacketMs < BridgeEngine.STALE_MS
        _state.update {
            it.copy(
                receiving = fresh, rawKmh = if (fresh) it.rawKmh else 0.0,
                outKmh = e.outputMs * 3.6, measuredM = e.measuredM, outputM = e.outputM, cadence = cadence,
            )
        }
    }

    // ---------- Ajustes ----------

    private fun saveFactor(f: Double) {
        prefs.edit().putFloat("factor_${state.value.mode}", f.toFloat()).apply()
        _state.update { it.copy(factor = f) }
    }

    fun setAutoCalibrate(on: Boolean) {
        engine?.autoCalibrate = on && !state.value.simulated
        prefs.edit().putBoolean("auto", on).apply()
        _state.update { it.copy(autoCalibrate = on) }
    }

    fun resetMeasured() {
        engine?.resetMeasured()
        _state.update { it.copy(measuredM = 0.0) }
    }

    /** Calibra pela distância que o painel mostrou desde que a contagem foi zerada. */
    fun calibrateFromPanel(panelM: Double) {
        val e = engine ?: return
        val f = BridgeEngine.factorFor(panelM, e.measuredM)
            ?: return message("Percorra pelo menos 200 m e confira a distância digitada, em metros.")
        // O ajuste feito à mão prevalece sobre o automático.
        if (e.mode == Mode.TREADMILL) setAutoCalibrate(false)
        e.factor = f
        saveFactor(f)
        resetMeasured()
        message("Calibrado: fator %.3f".format(f))
    }

    fun clearCalibration() {
        engine?.factor = 1.0
        saveFactor(1.0)
    }

    fun setWheel(mm: Int) {
        if (mm !in 500..3000) return message("O tamanho da roda deve ficar entre 500 e 3000 mm.")
        prefs.edit().putInt("wheel", mm).apply()
        _state.update { it.copy(wheelMm = mm, message = "Roda ajustada para $mm mm") }
    }

    // ---------- Bluetooth e encerramento ----------

    private fun onBluetoothState(s: Int) {
        if (s == BluetoothAdapter.STATE_TURNING_OFF || s == BluetoothAdapter.STATE_OFF) {
            if (state.value.scanning) stopScan()
            if (client != null) {
                client?.close(); client = null
                equipmentListener.onLost()
            }
            if (server != null) {
                server?.stop(); server = null
                _state.update { it.copy(watch = Link.LOST) }
            }
        } else if (s == BluetoothAdapter.STATE_ON && engine != null) {
            retryJob?.cancel()
            if (!state.value.simulated) openClient()
            if (state.value.watch == Link.LOST) openServer()
        }
    }

    fun stop() {
        stopScan()
        retryJob?.cancel(); tickJob?.cancel()
        client?.close(); client = null
        server?.stop(); server = null
        engine = null
        device = null
        if (::app.isInitialized) { Alerts.clearLost(app); BridgeService.stop(app) }
        _state.value = BridgeState()
    }
}
