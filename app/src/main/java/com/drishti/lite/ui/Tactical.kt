package com.drishti.lite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shared instrument-panel pieces: corner-bracketed frames, section headers and
 * status readouts. Everything is monospace and square-cornered on purpose.
 */

/** A bracketed panel with a label in its top rule, like a rack instrument. */
@Composable
fun TacticalFrame(
    label: String,
    modifier: Modifier = Modifier,
    accent: Color = DColors.PhosphorDim,
    right: String? = null,
    content: @Composable () -> Unit,
) {
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "▌$label",
                color = accent,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.6.sp,
            )
            Box(Modifier.weight(1f))
            if (right != null) {
                Text(right, color = DColors.TextDim, fontSize = 10.sp, letterSpacing = 0.8.sp)
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .background(DColors.Panel),
        ) {
            content()
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val c = 14f
                val col = accent.copy(alpha = 0.75f)
                drawRect(color = DColors.Line, style = Stroke(1f))
                // corner brackets
                drawLine(col, Offset(0f, 0f), Offset(c, 0f), 2f)
                drawLine(col, Offset(0f, 0f), Offset(0f, c), 2f)
                drawLine(col, Offset(w, 0f), Offset(w - c, 0f), 2f)
                drawLine(col, Offset(w, 0f), Offset(w, c), 2f)
                drawLine(col, Offset(0f, h), Offset(c, h), 2f)
                drawLine(col, Offset(0f, h), Offset(0f, h - c), 2f)
                drawLine(col, Offset(w, h), Offset(w - c, h), 2f)
                drawLine(col, Offset(w, h), Offset(w, h - c), 2f)
            }
        }
    }
}

/** A labelled readout: small dim caption over a bright monospace value. */
@Composable
fun Readout(label: String, value: String, color: Color = DColors.Phosphor, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, color = DColors.TextDim, fontSize = 9.sp, letterSpacing = 1.2.sp)
        Text(value, color = color, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

/** The thin strip of live numbers across the top of the scan screen. */
@Composable
fun StatusStrip(items: List<Triple<String, String, Color>>, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .background(DColors.PanelHi)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items.forEach { (label, value, color) ->
            Readout(label, value, color, Modifier.weight(1f))
        }
    }
}

/** A horizontal rule with optional centred caption. */
@Composable
fun Rule(text: String? = null, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(1.dp).background(DColors.Line))
        if (text != null) {
            Text(
                "  $text  ",
                color = DColors.TextDim,
                fontSize = 9.sp,
                letterSpacing = 1.4.sp,
            )
            Box(Modifier.weight(1f).height(1.dp).background(DColors.Line))
        }
    }
}
