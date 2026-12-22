package com.wbrcampos.treadmillbridge.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wbrcampos.treadmillbridge.*
import com.wbrcampos.treadmillbridge.ble.Output

private val Navy = Color(0xFF071A2B)
private val Surface = Color(0xFF0E2A42)
private val Turquoise = Color(0xFF2DD4BF)
private val Foam = Color(0xFFE6F4F7)
private val Mist = Color(0xFF9DB9C9)
private val Amber = Color(0xFFFFC857)

@Composable
fun OceanTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = Turquoise, onPrimary = Navy, background = Navy, onBackground = Foam,
        surface = Navy, onSurface = Foam, onSurfaceVariant = Mist,
        surfaceContainerHighest = Surface, outline = Color(0xFF47708A), secondary = Turquoise,
    ),
    content = content,
)

@Composable
fun BridgeScreen(s: BridgeState, permissionDenied: Boolean, withPermission: (() -> Unit) -> Unit) {
    BackHandler(s.step == Step.WATCH) { Bridge.goTo(Step.VALIDATE) }

    Surface(Modifier.fillMaxSize(), color = Navy) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Steps(s.step)
            if (permissionDenied) PermissionCard()
            s.message?.let { MessageCard(it) }
            if (s.step == Step.SCAN && s.diagnostics.isNotEmpty()) ShareDiagnostics()
            when (s.step) {
                Step.SCAN -> ScanStep(s, withPermission)
                Step.VALIDATE -> ValidateStep(s)
                Step.WATCH -> WatchStep(s)
            }
        }
    }
}

@Composable
private fun Steps(current: Step) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        Step.entries.forEach {
            Box(
                Modifier.weight(1f).height(4.dp).clip(CircleShape)
                    .background(if (it <= current) Turquoise else Surface)
            )
        }
    }
}

@Composable
private fun Title(title: String, text: String) {
    Text(title, fontSize = 26.sp, fontWeight = FontWeight.Bold, lineHeight = 32.sp)
    Text(text, color = Mist)
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surface).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp), content = content,
)

@Composable
private fun MessageCard(text: String) = Panel {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), color = Amber)
        TextButton(onClick = Bridge::clearMessage) { Text("OK") }
    }
}

@Composable
private fun PermissionCard() {
    val context = LocalContext.current
    Panel {
        Text("O app precisa da permissão de Bluetooth para achar a esteira e o relógio.", color = Amber)
        OutlinedButton(onClick = {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
            )
        }) { Text("Abrir permissões") }
    }
}

/** Envia o relatório técnico da esteira, para acrescentar suporte a ela. */
@Composable
private fun ShareDiagnostics() {
    val context = LocalContext.current
    OutlinedButton(onClick = {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Bridge.diagnosticsNow())
        context.startActivity(Intent.createChooser(send, "Enviar diagnóstico"))
    }) { Text("Enviar diagnóstico da esteira") }
}

@Composable
private fun BigChoice(title: String, text: String, onClick: () -> Unit) = Card(
    onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
    colors = CardDefaults.cardColors(containerColor = Surface, contentColor = Foam),
) {
    Column(Modifier.padding(20.dp)) {
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Turquoise)
        Text(text, color = Mist)
    }
}

@Composable
private fun ScanStep(s: BridgeState, withPermission: (() -> Unit) -> Unit) {
    Title("Conecte a esteira", "Ligue a esteira e feche outros apps conectados a ela. O RitmoLink só lê os dados, nunca a controla.")
    Button(
        onClick = { withPermission { if (s.scanning) Bridge.stopScan() else Bridge.startScan() } },
        modifier = Modifier.fillMaxWidth().height(52.dp),
    ) { Text(if (s.scanning) "Parar busca" else "Buscar esteira") }
    if (s.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
    s.found.forEach { f ->
        BigChoice(f.name, (if (f.compatible) "Provável esteira" else "Não identificado") + " · ${f.rssi} dBm") {
            withPermission { Bridge.connect(f) }
        }
    }
    TextButton(onClick = {
        withPermission { Bridge.simulate() }
    }) { Text("Testar só o relógio, com dados simulados") }
}

private fun Double.f(d: Int) = "%.${d}f".format(this)
private fun pace(kmh: Double): String {
    if (kmh < 1) return "--:--"
    val sec = Math.round(3600 / kmh).toInt()
    return "%d:%02d".format(sec / 60, sec % 60)
}

@Composable
private fun Status(label: String, link: Link, connectedText: String = "conectado") {
    val (color, text) = when (link) {
        Link.OFF -> Mist to "desligado"
        Link.CONNECTING -> Amber to "conectando…"
        Link.WAITING -> Amber to "aguardando"
        Link.CONNECTED -> Turquoise to connectedText
        Link.LOST -> Amber to "conexão perdida, aguardando voltar"
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Text("$label: $text")
    }
}

@Composable
private fun Line(label: String, value: String) = Row(Modifier.fillMaxWidth()) {
    Text(label, Modifier.weight(1f), color = Mist)
    Text(value, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun ValidateStep(s: BridgeState) {
    Title("Confira com o painel", "Compare a velocidade abaixo com a da esteira antes de ligar o relógio.")
    Panel {
        Status(
            s.equipmentName, s.equipment,
            if (s.simulated) "dados fictícios" else if (s.receiving) "recebendo dados" else "sem dados ainda",
        )
        Row(verticalAlignment = Alignment.Bottom) {
            Text(s.rawKmh.f(1), fontSize = 72.sp, lineHeight = 76.sp, fontWeight = FontWeight.Bold, color = Turquoise)
            Text(" km/h", Modifier.padding(bottom = 12.dp), color = Mist)
        }
        if (s.protocol.isNotEmpty()) Line("Protocolo", s.protocol)
        Line("Ritmo", "${pace(s.rawKmh)} /km")
        Line("Distância contada pelo app", "${s.measuredM.f(0)} m")
        s.equipmentM?.let { Line("Distância informada pela esteira", "$it m") }
        s.inclinePct?.let { Line("Inclinação informada", "${it.f(1)}%") }
        if (s.cadenceReal) Line("Cadência", "${s.cadence.f(0)} passos/min")
    }
    Button(
        onClick = Bridge::startWatch, enabled = s.receiving || s.watch != Link.OFF,
        modifier = Modifier.fillMaxWidth().height(52.dp),
    ) { Text(if (s.watch == Link.OFF) "Os dados batem, conectar relógio" else "Ver relógio") }
    if (!s.simulated) { Calibration(s); ShareDiagnostics() }
    TextButton(onClick = Bridge::stop) { Text("Trocar esteira") }
}

@Composable
private fun NumberRow(label: String, button: String, onOk: (Int) -> Unit) {
    var text by remember { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            text, { v -> text = v.filter(Char::isDigit).take(6) }, Modifier.weight(1f),
            label = { Text(label) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        Button(onClick = { text.toIntOrNull()?.let(onOk) }, enabled = text.isNotEmpty()) { Text(button) }
    }
}

@Composable
private fun Calibration(s: BridgeState) = Panel {
    Text("Calibração", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Automática")
            Text("A cada 1 km, se a esteira informar a distância", color = Mist, fontSize = 13.sp)
        }
        Switch(s.autoCalibrate, Bridge::setAutoCalibrate)
    }
    Text(
        "Pelo painel: zere a contagem junto com a esteira, percorra 200 m ou mais e digite a distância do painel.",
        color = Mist, fontSize = 13.sp,
    )
    NumberRow("Distância do painel (m)", "Calibrar") { Bridge.calibrateFromPanel(it.toDouble()) }
    Line("Fator atual", s.factor.f(3))
    Row {
        TextButton(onClick = Bridge::resetMeasured) { Text("Zerar contagem") }
        TextButton(onClick = Bridge::clearCalibration) { Text("Limpar calibração") }
    }
}

@Composable
private fun WatchStep(s: BridgeState) {
    val pod = s.output == Output.FOOT_POD
    if (s.watch == Link.CONNECTED) Title("Pronto para treinar", "Inicie a atividade no relógio. Pode apagar a tela.")
    else Title("Conecte o relógio", "O celular aparece para o relógio como um sensor de corrida.")
    if (s.simulated) Panel { Text("Simulação: o relógio está recebendo dados fictícios.", color = Amber) }
    Panel {
        Status(s.equipmentName, s.equipment)
        Status("Relógio", s.watch)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                pace(s.outKmh), fontSize = 72.sp, lineHeight = 76.sp, fontWeight = FontWeight.Bold, color = Turquoise,
            )
            Text(" /km", Modifier.padding(bottom = 12.dp), color = Mist)
        }
        Line("Velocidade enviada", "${s.outKmh.f(1)} km/h")
        Line("Distância enviada", "${(s.outputM / 1000).f(2)} km")
        if (pod) Line(if (s.cadenceReal) "Cadência" else "Cadência estimada", "${s.cadence.f(0)} passos/min")
    }
    if (s.watch == Link.OFF) Button(onClick = Bridge::startWatch, Modifier.fillMaxWidth()) { Text("Tentar de novo") }
    else if (s.watch != Link.CONNECTED) Panel {
        Text("Tipo de sensor", fontWeight = FontWeight.SemiBold)
        OutputOption("Foot pod", "Garmin e outros relógios que aceitam foot pod Bluetooth", pod) {
            Bridge.setOutput(Output.FOOT_POD)
        }
        OutputOption("Esteira FTMS (experimental)", "Relógios e apps que se conectam direto a esteiras Bluetooth", !pod) {
            Bridge.setOutput(Output.TREADMILL)
        }
        Text("No relógio", fontWeight = FontWeight.SemiBold)
        Text("1. Abra o menu de sensores e escolha adicionar um novo.")
        Text(if (pod) "2. Escolha Foot Pod (ou procurar todos)." else "2. Escolha esteira ou equipamento de academia.")
        Text("3. Selecione o sensor com o nome deste celular.")
        if (pod) Text("4. No Garmin, deixe Velocidade e Distância do foot pod em Sempre. Em outros, desligue a calibração por GPS.")
    }
    OutlinedButton(onClick = { Bridge.goTo(Step.VALIDATE) }, Modifier.fillMaxWidth()) { Text("Ver dados e calibração") }
    TextButton(onClick = Bridge::stop) { Text("Encerrar") }
}

@Composable
private fun OutputOption(title: String, text: String, selected: Boolean, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick),
    verticalAlignment = Alignment.CenterVertically,
) {
    RadioButton(selected, onClick = null, modifier = Modifier.padding(8.dp))
    Column { Text(title); Text(text, color = Mist, fontSize = 13.sp) }
}
