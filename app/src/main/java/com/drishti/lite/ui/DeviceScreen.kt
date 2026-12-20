package com.drishti.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drishti.lite.BuildConfig
import com.drishti.lite.core.ScanController

@Composable
fun DeviceScreen() {
    val st by ScanController.state.collectAsStateWithLifecycle()
    Column(
        Modifier.background(DColors.Bg).verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("RECEIVER", color = DColors.Phosphor, fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 2.sp)
        Text(st.message, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!st.deviceOpen) Button(onClick = { ScanController.connect() }) { Text("Connect") }
            else OutlinedButton(onClick = { ScanController.disconnect() }) { Text("Disconnect") }
        }
        if (st.deviceInfo.isNotBlank()) {
            Card(colors = CardDefaults.cardColors(containerColor = DColors.Panel), modifier = Modifier.fillMaxWidth()) {
                Text(st.deviceInfo, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(10.dp))
            }
        }

        Text("SIGNAL CHAIN", color = DColors.Phosphor, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.6.sp)
        Info(
            "Your setup: wideband antenna → HackRF → USB-C cable → phone.\n" +
                "This works, and the phone powers the HackRF. Expect shorter range, and " +
                "expect the phone battery to drain quickly.\n\n" +
                "To add range later: antenna → bandpass filter → LNA → HackRF → phone, with the " +
                "filter BEFORE the LNA. That needs externally powered USB, because the LNA and " +
                "HackRF together draw more than a phone port supplies.",
        )

        Text("READING THE NUMBERS", color = DColors.Phosphor, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.6.sp)
        Info(
            "Sweeps/s is the important one: 70-90 on 2.4 GHz, 40-55 on 5.8 GHz is healthy.\n" +
                "In sweep mode the HackRF sends one block per tuning step, so around 13 MB/s " +
                "is normal and correct — it is not a fault.",
        )

        Text("SAFETY", color = DColors.Phosphor, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.6.sp)
        Info(
            "• Receive only: this app never transmits.\n" +
                "• HackRF built-in RF amp is always OFF (external LNA used).\n" +
                "• Bias-tee only if the LNA accepts 3.3 V on its RF port and is connected directly to the HackRF.\n" +
                "• PortaPack: choose HackRF mode on the PortaPack before connecting.",
        )

        Text("LIMITS", color = DColors.Phosphor, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.6.sp)
        Info(
            "• Detects drones only while they transmit (control link or video).\n" +
                "• A drone on a pre-programmed route with radio off, or flown over 4G/LTE, is invisible.\n" +
                "• Wi-Fi is scored down automatically, but a strong router nearby can still show: " +
                "use Calibrate with no drone nearby, and Ignore your own router.\n" +
                "• Range depends on drone power, antenna and local noise — confirm with your own drone.\n" +
                "• No exact position: signal strength only (rough bearing with a directional antenna).",
        )

        Rule()
        Text(
            "BUILD ${BuildConfig.VERSION_NAME}   ·   if this is not the build you just pushed, " +
                "the phone is running an older APK",
            fontSize = 10.sp, color = DColors.Amber,
        )
    }
}

@Composable
private fun Info(text: String) {
    Card(colors = CardDefaults.cardColors(containerColor = DColors.Panel), modifier = Modifier.fillMaxWidth()) {
        Text(text, fontSize = 13.sp, modifier = Modifier.padding(10.dp))
    }
}
