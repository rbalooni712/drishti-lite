package com.drishti.lite

import android.Manifest
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.drishti.lite.ui.DColors
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.drishti.lite.core.ScanController
import com.drishti.lite.ui.DeviceScreen
import com.drishti.lite.ui.DrishtiTheme
import com.drishti.lite.ui.LogScreen
import com.drishti.lite.ui.ScanScreen

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ScanController.init(applicationContext)
        handleUsbIntent(intent)
        setContent {
            DrishtiTheme {
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                    DrishtiApp()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbIntent(intent)
    }

    /** Plugging in the HackRF opens the app with USB permission already granted. */
    private fun handleUsbIntent(i: Intent?) {
        if (i?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) ScanController.connect()
    }
}

@Composable
private fun DrishtiApp() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    // Remote ID arrives on the phone's own Bluetooth and Wi-Fi, so the watch is
    // restarted once the user answers: the scanner silently does nothing until
    // the scan permission is actually held.
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ScanController.restartRemoteId()
    }
    LaunchedEffect(Unit) {
        val list = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) list += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 31) list += Manifest.permission.BLUETOOTH_SCAN
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.NEARBY_WIFI_DEVICES
        perms.launch(list.toTypedArray())
    }
    Column(Modifier.fillMaxSize().background(DColors.Bg).safeDrawingPadding()) {
        Row(
            Modifier.fillMaxWidth().background(DColors.PanelHi).padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "DRISHTI LITE",
                color = DColors.Phosphor,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                letterSpacing = 3.sp,
            )
            Box(Modifier.weight(1f))
            Text("PASSIVE RF · RX ONLY", color = DColors.TextDim, fontSize = 9.sp, letterSpacing = 1.2.sp)
        }
        TabRow(selectedTabIndex = tab, containerColor = DColors.Panel, contentColor = DColors.Phosphor) {
            listOf("SCAN", "LOGS", "SYSTEM").forEachIndexed { i, title ->
                Tab(
                    selected = tab == i,
                    onClick = { tab = i },
                    text = {
                        Text(
                            title,
                            fontSize = 11.sp,
                            letterSpacing = 1.4.sp,
                            color = if (tab == i) DColors.Phosphor else DColors.TextDim,
                        )
                    },
                )
            }
        }
        Box(Modifier.fillMaxSize().background(DColors.Bg)) {
            when (tab) {
                0 -> ScanScreen()
                1 -> LogScreen(onReplayStarted = { tab = 0 })
                else -> DeviceScreen()
            }
        }
    }
}
