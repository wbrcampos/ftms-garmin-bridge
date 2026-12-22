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
import android.os.SystemClock
import com.wbrcampos.treadmillbridge.ble.EquipmentClient
import com.wbrcampos.treadmillbridge.ble.Output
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

enum class Step { SCAN, VALIDATE, WATCH }
enum class Link { OFF, CONNECTING, WAITING, CONNECTED, LOST }

data class Found(val device: BluetoothDevice, val name: String, val rssi: Int, val compatible: Boolean)

data class BridgeState(
    val step: Step = Step.SCAN,
    val output: Output = Output.FOOT_POD,
    val protocol: String = "",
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
    val cadenceReal: Boolean = false,
    val factor: Double = 1.0,
    val autoCalibrate: Boolean = true,
    /** Texto técnico para acrescentar suporte a uma esteira nova. */
    val diagnostics: String = "",
    val message: String? = null,
)

/** Coordena esteira, cálculo e relógio. Tudo roda na thread principal. */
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
    private val stepRate = StepRate()
    private var realCadence: Double? = null
    private var cadenceMs = 0L
    private val packets = ArrayDeque<String>()
    private var servicesReport = ""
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
        _state.value = initialState()
    }

    fun clearMessage() = _state.update { it.copy(message = null) }
    private fun message(text: String) = _state.update { it.copy(message = text) }

    private fun initialState() = BridgeState(
        autoCalibrate = prefs.getBoolean("auto", true),
        output = if (prefs.getBoolean("ftms_out", false)) Output.TREADMILL else Output.FOOT_POD,
    )

    // ---------- 1. Busca ----------

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val record = result.scanRecord
            val advertised = record?.serviceUuids.orEmpty() + record?.serviceData?.keys.orEmpty()
            val name = record?.deviceName ?: result.device.name
            val compatible = advertised.any { Uuids.short(it.uuid) in Protocol.advertised } ||
                name?.startsWith("FS-", ignoreCase = true) == true ||
                name?.contains("walkingpad", ignoreCase = true) == true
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
            ?: return message("Ligue o Bluetooth para buscar a esteira.")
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

    // ---------- 2. Esteira ----------

    fun connect(found: Found) {
        stopScan()
        device = found.device
        begin(found.name, simulated = false)
        openClient()
    }

    /** Velocidade fictícia para testar a ligação com o relógio sem a esteira. */
    fun simulate() {
        stopScan()
        device = null
        begin("Simulação", simulated = true)
        _state.update { it.copy(equipment = Link.CONNECTED) }
    }

    private fun begin(name: String, simulated: Boolean) {
        val s = state.value
        resetCadence()
        packets.clear()
        servicesReport = ""
        lastPacketMs = 0
        // Cada esteira guarda a própria calibração.
        val factor = device?.let { prefs.getFloat("factor_${it.address}", 1f).toDouble() } ?: 1.0
        engine = BridgeEngine(factor, s.autoCalibrate && !simulated)
        _state.update {
            it.copy(
                step = Step.VALIDATE, equipmentName = name, simulated = simulated,
                equipment = Link.CONNECTING, factor = factor, diagnostics = "", message = null,
            )
        }
        BridgeService.start(app)
        tickJob?.cancel()
        tickJob = scope.launch { while (isActive) { tick(); delay(1_000) } }
    }

    private fun openClient() {
        val d = device ?: return
        client?.close()
        client = EquipmentClient(app, d, state.value.equipmentName, equipmentListener).also { it.connect() }
    }

    private val equipmentListener = object : EquipmentClient.Listener {
        override fun onServices(report: String) {
            servicesReport = report
            updateDiagnostics()
        }

        override fun onReady(protocol: Protocol) {
            Alerts.clearLost(app)
            _state.update { it.copy(equipment = Link.CONNECTED, protocol = protocol.label) }
        }

        override fun onData(protocol: Protocol, bytes: ByteArray) {
            val e = engine ?: return
            val t = now()
            packets.addLast(bytes.joinToString(" ") { "%02X".format(it) })
            if (packets.size > 20) packets.removeFirst()
            val data = protocol.parse(bytes) ?: return
            data.speedKmh?.let { e.onSpeed(it, t); lastPacketMs = t }
            data.distanceM?.let { if (e.onEquipmentDistance(it)) saveFactor(e.factor) }
            (data.stepsPerMin ?: data.steps?.let { stepRate.update(it, t) })?.let { realCadence = it; cadenceMs = t }
            _state.update {
                it.copy(
                    rawKmh = data.speedKmh ?: it.rawKmh,
                    equipmentM = data.distanceM ?: it.equipmentM,
                    inclinePct = data.inclinePct ?: it.inclinePct,
                )
            }
        }

        override fun onLost() {
            engine?.onDisconnected()
            resetCadence()
            // Só alerta quando havia conexão de fato, não a cada nova tentativa.
            if (state.value.equipment == Link.CONNECTED) {
                Alerts.lost(app, "Conexão com ${state.value.equipmentName} perdida", "Tentando reconectar…")
            }
            _state.update { it.copy(equipment = Link.LOST, rawKmh = 0.0) }
            retryJob?.cancel()
            retryJob = scope.launch { delay(3_000); if (bluetoothOn) openClient() }
        }

        override fun onUnsupported() {
            val report = state.value.diagnostics
            stop()
            _state.update {
                it.copy(
                    diagnostics = report,
                    message = "O app ainda não conhece o protocolo deste aparelho. Se for uma esteira, envie o diagnóstico.",
                )
            }
        }
    }

    private fun resetCadence() { stepRate.reset(); realCadence = null }

    private fun updateDiagnostics() = _state.update {
        it.copy(
            diagnostics = "RitmoLink\nAparelho: ${it.equipmentName}\nProtocolo: ${it.protocol.ifEmpty { "nenhum" }}\n" +
                "$servicesReport\nPacotes:\n${packets.joinToString("\n")}"
        )
    }

    /** Atualiza e devolve o diagnóstico com os últimos pacotes. */
    fun diagnosticsNow(): String {
        if (engine != null) updateDiagnostics()
        return state.value.diagnostics
    }

    // ---------- 3. Relógio ----------

    fun goTo(step: Step) = _state.update { it.copy(step = step) }

    fun startWatch() {
        goTo(Step.WATCH)
        if (server == null) openServer()
    }

    private fun openServer() {
        if (!bluetoothOn) return message("Ligue o Bluetooth para conectar o relógio.")
        _state.update { it.copy(watch = Link.CONNECTING, message = null) }
        server = SensorServer(app, state.value.output, watchListener).also { it.start() }
    }

    fun setOutput(output: Output) {
        if (output == state.value.output) return
        prefs.edit().putBoolean("ftms_out", output == Output.TREADMILL).apply()
        server?.stop(); server = null
        _state.update { it.copy(output = output, watch = Link.OFF) }
        openServer()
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
            val kmh = 10.0
            e.onSpeed(kmh, t)
            lastPacketMs = t
            _state.update { it.copy(rawKmh = kmh) }
        }
        e.tick(t)
        val real = realCadence?.takeIf { t - cadenceMs < BridgeEngine.STALE_MS && e.outputMs > 0 }
        val cadence = real ?: BridgeEngine.estimateSteps(e.outputMs * 3.6)
        server?.send(
            if (state.value.output == Output.FOOT_POD) Rsc.encode(e.outputMs, cadence, e.outputM)
            else FtmsOut.encode(e.outputMs, e.outputM, state.value.inclinePct ?: 0.0)
        )
        val fresh = lastPacketMs > 0 && t - lastPacketMs < BridgeEngine.STALE_MS
        _state.update {
            it.copy(
                receiving = fresh, rawKmh = if (fresh) it.rawKmh else 0.0,
                outKmh = e.outputMs * 3.6, measuredM = e.measuredM, outputM = e.outputM,
                cadence = cadence, cadenceReal = real != null,
            )
        }
    }

    // ---------- Ajustes ----------

    private fun saveFactor(f: Double) {
        device?.let { prefs.edit().putFloat("factor_${it.address}", f.toFloat()).apply() }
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
        setAutoCalibrate(false)
        e.factor = f
        saveFactor(f)
        resetMeasured()
        message("Calibrado: fator %.3f".format(f))
    }

    fun clearCalibration() {
        engine?.factor = 1.0
        saveFactor(1.0)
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
        _state.value = initialState()
    }
}
