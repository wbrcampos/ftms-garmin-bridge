package com.wbrcampos.treadmillbridge

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wbrcampos.treadmillbridge.ui.BridgeScreen
import com.wbrcampos.treadmillbridge.ui.OceanTheme

class MainActivity : ComponentActivity() {
    private val required = when {
        Build.VERSION.SDK_INT >= 31 -> listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE,
        )
        else -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    }
    private val optional =
        if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()

    private fun granted() = required.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val navy = 0xFF071A2B.toInt()
        enableEdgeToEdge(SystemBarStyle.dark(navy), SystemBarStyle.dark(navy))
        setContent {
            val state by Bridge.state.collectAsStateWithLifecycle()
            var denied by remember { mutableStateOf(false) }
            var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
            val launcher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) {
                denied = !granted()
                if (!denied) pending?.invoke()
                pending = null
            }

            val active = state.step == Step.VALIDATE || state.step == Step.WATCH
            LaunchedEffect(active) {
                if (active) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            OceanTheme {
                BridgeScreen(state, denied) { action ->
                    if (granted()) { denied = false; action() }
                    else { pending = action; launcher.launch((required + optional).toTypedArray()) }
                }
            }
        }
    }
}
