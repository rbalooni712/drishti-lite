package com.drishti.desktop

import com.drishti.lite.core.DetectorResult
import com.drishti.lite.core.SignalClass
import com.drishti.lite.core.Threat
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.util.Locale
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Laptop display for the test bench: the same tactical spectrum, waterfall and
 * contact list the phone shows, so the two can be compared side by side.
 * Painting is plain Swing; the engine thread only drops data in and repaints.
 */
class DesktopWindow(private val engine: Engine) {

    private val bg = Color(6, 10, 12)
    private val panelC = Color(12, 19, 22)
    private val grid = Color(24, 38, 43)
    private val phosphor = Color(118, 199, 161)
    private val ice = Color(111, 168, 191)
    private val amber = Color(201, 151, 47)
    private val ember = Color(210, 118, 63)
    private val crimson = Color(196, 84, 95)
    private val textC = Color(184, 199, 204)
    private val dim = Color(110, 131, 138)
    private val tracePeak = Color(217, 160, 91)
    private val traceAvg = phosphor
    private val traceFloor = Color(74, 97, 104)
    private val traceThresh = Color(142, 85, 96)

    private val mono = Font(Font.MONOSPACED, Font.PLAIN, 11)
    private val monoBold = Font(Font.MONOSPACED, Font.BOLD, 20)
    private val monoSmall = Font(Font.MONOSPACED, Font.PLAIN, 10)

    @Volatile private var result: DetectorResult? = null
    @Volatile private var avg: FloatArray = FloatArray(0)
    @Volatile private var peak: FloatArray = FloatArray(0)
    @Volatile private var floor: FloatArray = FloatArray(0)

    private val wfW = 1024
    private val wfH = 360
    private val wf = BufferedImage(wfW, wfH, BufferedImage.TYPE_INT_RGB)
    private val rowBuf = IntArray(wfW)
    private var head = 0

    private val spectrumPanel = object : JPanel() {
        override fun paintComponent(g: Graphics) { super.paintComponent(g); drawSpectrum(g as Graphics2D, width, height) }
    }
    private val waterfallPanel = object : JPanel() {
        override fun paintComponent(g: Graphics) { super.paintComponent(g); drawWaterfall(g as Graphics2D, width, height) }
    }
    private val sidePanel = object : JPanel() {
        override fun paintComponent(g: Graphics) { super.paintComponent(g); drawSide(g as Graphics2D, width, height) }
    }

    init {
        val palette = IntArray(256)
        for (i in 0 until 256) palette[i] = rampColor(i / 255f)
        PALETTE = palette
        val g = wf.createGraphics()
        g.color = Color(5, 10, 12)
        g.fillRect(0, 0, wfW, wfH)
        g.dispose()

        SwingUtilities.invokeLater {
            val f = JFrame("DRISHTI LITE — desktop test bench  ·  ${engine.band.label}")
            f.defaultCloseOperation = JFrame.EXIT_ON_CLOSE
            listOf(spectrumPanel, waterfallPanel, sidePanel).forEach { it.background = bg }
            spectrumPanel.preferredSize = Dimension(1100, 220)
            waterfallPanel.preferredSize = Dimension(1100, 360)
            sidePanel.preferredSize = Dimension(360, 0)

            val left = JPanel(BorderLayout()).apply {
                background = bg
                add(spectrumPanel, BorderLayout.NORTH)
                add(waterfallPanel, BorderLayout.CENTER)
            }
            f.contentPane.background = bg
            f.contentPane.layout = BorderLayout()
            f.contentPane.add(left, BorderLayout.CENTER)
            f.contentPane.add(sidePanel, BorderLayout.EAST)
            f.pack()
            f.setLocationRelativeTo(null)
            f.isVisible = true
        }
    }

    /** Called from the reader thread with each completed frame. */
    fun update(res: DetectorResult) {
        result = res
        avg = engine.displayAvg.copyOf()
        peak = engine.displayPeak.copyOf()
        floor = res.floorDb.copyOf()
        pushWaterfall(res)
        spectrumPanel.repaint()
        waterfallPanel.repaint()
        sidePanel.repaint()
    }

    private fun pushWaterfall(res: DetectorResult) {
        val p = peak
        if (p.isEmpty()) return
        val lo = res.refDb - 3f
        val range = 45f
        for (x in 0 until wfW) {
            val a = x * p.size / wfW
            val b = max(a + 1, (x + 1) * p.size / wfW)
            var m = p[a]
            for (k in a + 1 until b) if (p[k] > m) m = p[k]
            val t = ((m - lo) / range).coerceIn(0f, 1f)
            rowBuf[x] = PALETTE[(t * 255).toInt()]
        }
        head = (head - 1 + wfH) % wfH
        wf.setRGB(0, head, wfW, 1, rowBuf, 0, wfW)
    }

    private fun gfx(g: Graphics2D) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    }

    private fun drawSpectrum(g: Graphics2D, w: Int, h: Int) {
        gfx(g)
        g.color = panelC; g.fillRect(0, 0, w, h)
        val a = avg; val p = peak; val fl = floor
        val res = result
        if (a.isEmpty() || res == null) { label(g, 8, 16, "WAITING FOR DATA…", dim); return }

        val ref = res.refDb
        val lo = ref - 10f
        val hi = ref + 55f
        fun y(db: Float) = (h * (1f - ((db - lo) / (hi - lo)).coerceIn(0f, 1f))).roundToInt()

        g.color = grid
        var dbv = (Math.ceil((lo / 10f).toDouble()) * 10).toFloat()
        while (dbv < hi) {
            val yy = y(dbv)
            g.drawLine(0, yy, w, yy)
            label(g, 3, yy - 2, "${dbv.roundToInt()}", dim)
            dbv += 10f
        }
        val minM = engine.firstBinHz / 1e6
        val maxM = minM + (a.size - 1) * engine.binHzValue / 1e6
        var m = Math.ceil(minM / engine.band.tickMHz) * engine.band.tickMHz
        while (m <= maxM) {
            val x = ((m - minM) / (maxM - minM) * w).roundToInt()
            g.color = grid; g.drawLine(x, 0, x, h)
            label(g, x + 3, h - 4, m.roundToInt().toString(), dim)
            m += engine.band.tickMHz
        }

        fun trace(v: FloatArray, c: Color, width: Float, offset: Float = 0f) {
            if (v.size < 2) return
            g.color = c
            g.stroke = BasicStroke(width)
            var px = 0; var py = y(v[0] + offset)
            for (i in 1 until v.size) {
                val x = i * w / (v.size - 1)
                val yy = y(v[i] + offset)
                g.drawLine(px, py, x, yy)
                px = x; py = yy
            }
        }
        trace(fl, traceFloor, 1f)
        trace(fl, traceThresh, 1f, 10f)
        trace(a, traceAvg, 1.6f)
        trace(p, tracePeak, 1.2f)

        g.color = threatColor(res.threat)
        g.font = monoSmall
        g.drawString("SPECTRUM  ${engine.band.label}", 8, 12)
    }

    private fun drawWaterfall(g: Graphics2D, w: Int, h: Int) {
        val topRows = wfH - head
        val splitY = (h.toLong() * topRows / wfH).toInt()
        if (topRows > 0 && splitY > 0) {
            g.drawImage(wf, 0, 0, w, splitY, 0, head, wfW, wfH, null)
        }
        if (head > 0 && h - splitY > 0) {
            g.drawImage(wf, 0, splitY, w, h, 0, 0, wfW, head, null)
        }
        g.color = dim
        g.font = monoSmall
        g.drawString("WATERFALL", 8, 12)
    }

    private fun drawSide(g: Graphics2D, w: Int, h: Int) {
        gfx(g)
        g.color = panelC; g.fillRect(0, 0, w, h)
        val res = result
        var y = 28

        g.font = monoBold
        if (res == null) {
            g.color = dim; g.drawString("STANDBY", 12, y)
            return
        }
        g.color = threatColor(res.threat)
        g.drawString(res.threat.label, 12, y)
        y += 20
        g.font = mono
        g.color = textC
        g.drawString("score ${res.score}   hops ${res.hopChannels}", 12, y); y += 16
        g.color = dim
        g.drawString("frames ${engine.framesProcessed}  sweeps ${engine.sweepsSeen}", 12, y); y += 22

        g.color = dim; g.font = monoSmall
        g.drawString("CONTACTS", 12, y); y += 6
        g.drawLine(12, y, w - 12, y); y += 16

        g.font = mono
        res.tracks.take(14).forEach { t ->
            val c = when {
                t.score >= Threat.ALERT.minScore -> crimson
                t.score >= Threat.WARNING.minScore -> ember
                else -> amber
            }
            val tag = when (t.cls) {
                SignalClass.RC_CONTROL -> "RC "
                SignalClass.FPV_VIDEO -> "FPV"
                SignalClass.VIDEO_OFF_GRID, SignalClass.VIDEO_LINK -> "VID"
                SignalClass.WIFI_LIKE -> "WIFI"
                else -> "SIG"
            }
            g.color = c
            g.drawString("%-4s %9.3f MHz".format(tag, t.centerMHz), 12, y); y += 14
            g.color = dim
            g.font = monoSmall
            g.drawString(
                "     %.1f MHz  +%.0f dB  score %d".format(Locale.US, t.bandwidthMHz, t.excessDb, t.score),
                12, y,
            )
            y += 16
            g.font = mono
        }
        if (res.tracks.isEmpty()) { g.color = dim; g.drawString("none", 12, y) }
    }

    private fun label(g: Graphics2D, x: Int, y: Int, s: String, c: Color) {
        g.color = c; g.font = monoSmall; g.drawString(s, x, y)
    }

    private fun threatColor(t: Threat): Color = when (t) {
        Threat.CLEAR -> phosphor
        Threat.WATCH -> amber
        Threat.WARNING -> ember
        Threat.ALERT -> crimson
    }

    private fun rampColor(t: Float): Int {
        val stops = listOf(
            0.00f to intArrayOf(5, 10, 12),
            0.28f to intArrayOf(14, 58, 58),
            0.52f to intArrayOf(46, 139, 99),
            0.74f to intArrayOf(201, 151, 47),
            1.00f to intArrayOf(224, 87, 74),
        )
        var k = 0
        for (i in 0 until stops.size - 1) if (t >= stops[i].first) k = i
        val (t0, c0) = stops[k]
        val (t1, c1) = stops[k + 1]
        val u = ((t - t0) / (t1 - t0)).coerceIn(0f, 1f)
        fun mix(i: Int) = (c0[i] + (c1[i] - c0[i]) * u).roundToInt()
        return (mix(0) shl 16) or (mix(1) shl 8) or mix(2)
    }

    companion object {
        private var PALETTE = IntArray(256)
    }
}
