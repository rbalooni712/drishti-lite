package com.drishti.lite.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drishti.lite.core.Motion
import com.drishti.lite.core.ScanController
import com.drishti.lite.core.ScanState
import com.drishti.lite.core.confirm.ThreatRegistry
import java.util.Locale

/*
 * The VIEW FEED button and the drone summary at the top of the video window.
 */

/**
 * A drone with a video-capable signal. Not one known only by its Wi-Fi network
 * name, and not a Remote ID broadcast, which has no frequency.
 */
fun hasFeed(t: ThreatRegistry.Threat): Boolean =
    t.role == ThreatRegistry.Role.DRONE && t.freqMHz > 0.0 &&
        t.source != ThreatRegistry.Source.WIFI

/** The button on a drone's popup and on its card. */
@Composable
fun ViewFeedButton(onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = DColors.Phosphor, contentColor = Color(0xFF04120C)),
    ) { Text("VIEW FEED", fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp) }
}

/** Which drone this is and what it is doing, plus the siren's off switch. */
@Composable
fun DroneInfo(st: ScanState, opened: ThreatRegistry.Threat) {
    val live = st.threats.firstOrNull { it.id == opened.id }
    val t = live ?: opened
    val trend = st.motion[t.id]?.trend?.takeIf { it != Motion.Trend.UNKNOWN }?.label
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        Text("${t.id}  ${t.name}", color = DColors.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Text(
            listOfNotNull(
                "Detected at %.1f MHz".format(Locale.US, t.freqMHz),
                t.detail.takeIf { it.isNotBlank() },
                trend,
                if (live == null) "SIGNAL LOST" else null,
            ).joinToString(" · "),
            color = DColors.TextDim,
            fontSize = 11.sp,
        )
        if (st.sirenOn) {
            Button(
                onClick = { ScanController.acknowledge() },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = DColors.Crimson),
            ) { Text("ACKNOWLEDGE SIREN", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
        }
    }
}
