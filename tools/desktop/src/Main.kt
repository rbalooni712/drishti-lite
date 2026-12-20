package com.drishti.desktop

import com.drishti.lite.core.Band
import com.drishti.lite.core.BandMode
import com.drishti.lite.core.ScanSettings
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/**
 * DRISHTI LITE desktop test bench.
 *
 * Runs the phone app's detection code on a laptop with the HackRF plugged
 * into the laptop instead, so the whole chain can be proved against real
 * signals before an APK goes anywhere near the phone.
 *
 *   --live            drive the HackRF now (spawns hackrf_sweep)
 *   --file <csv>      replay a saved hackrf_sweep capture
 *   --band 2.4|5.8    which band (default 2.4)
 *   --gui             show the waterfall window (default for --live)
 *   --no-gui          console only
 *   --sweep <path>    path to hackrf_sweep executable
 *   --out <dir>       where to write logs (default ./drishti-out/<timestamp>)
 *   --lna / --vga     gains, default 16 / 20
 */
object Main {
    const val BIN_HZ = 39062.5   // matches the app: 20 MHz / 512-point FFT

    @JvmStatic
    fun main(argv: Array<String>) {
        var live = false
        var file: String? = null
        var bandArg = "2.4"
        var gui: Boolean? = null
        var sweepExe = defaultSweepExe()
        var out: String? = null
        var lna = 16
        var vga = 20
        var iq = false
        var iqFile: String? = null
        var freqMHz = 0.0
        var transferExe = defaultTransferExe()

        var i = 0
        while (i < argv.size) {
            when (argv[i]) {
                "--live" -> live = true
                "--file" -> file = argv.getOrNull(++i)
                "--band" -> bandArg = argv.getOrNull(++i) ?: "2.4"
                "--gui" -> gui = true
                "--no-gui" -> gui = false
                "--sweep" -> sweepExe = argv.getOrNull(++i) ?: sweepExe
                "--out" -> out = argv.getOrNull(++i)
                "--iq" -> iq = true
                "--iq-file" -> { iqFile = argv.getOrNull(++i); iq = true }
                "--freq" -> freqMHz = argv.getOrNull(++i)?.toDoubleOrNull() ?: 0.0
                "--transfer" -> transferExe = argv.getOrNull(++i) ?: transferExe
                "--lna" -> lna = argv.getOrNull(++i)?.toIntOrNull() ?: lna
                "--vga" -> vga = argv.getOrNull(++i)?.toIntOrNull() ?: vga
                "-h", "--help" -> { println(usage()); return }
                else -> println("ignoring unknown option: ${argv[i]}")
            }
            i++
        }
        if (!live && file == null && !iq) {
            println(usage())
            exitProcess(1)
        }
        if (iq && freqMHz <= 0.0) {
            println("--iq needs --freq <MHz>, e.g. --freq 5800")
            exitProcess(1)
        }

        val band = if (bandArg.startsWith("5")) Band.B58 else Band.B24
        val settings = ScanSettings(
            bandMode = if (band == Band.B58) BandMode.B58 else BandMode.B24,
            lnaGain = lna, vgaGain = vga, autoGain = false,
        )
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outDir = File(out ?: "drishti-out/$stamp")

        println("DRISHTI LITE desktop test bench")
        println("  band    : ${band.label}  (${band.sweepMinMHz}-${band.sweepMaxMHz} MHz)")
        println("  bin     : ${BIN_HZ} Hz")
        println("  logs    : ${outDir.absolutePath}")
        println()

        val engine = Engine(band, BIN_HZ, settings, outDir)
        val showGui = gui ?: live

        when {
            iq -> runIq(engine, freqMHz, iqFile, transferExe, lna, vga, showGui)
            file != null -> replayFile(engine, File(file), showGui)
            else -> runLive(engine, band, sweepExe, lna, vga, showGui)
        }
    }

    private fun replayFile(engine: Engine, f: File, gui: Boolean) {
        if (!f.isFile) {
            println("No such file: ${f.absolutePath}")
            exitProcess(1)
        }
        val window = if (gui) DesktopWindow(engine) else null
        println("Replaying ${f.name} (${f.length() / 1024} KB)…")
        var lines = 0L
        f.forEachLine { line ->
            lines++
            engine.accept(line)?.let { window?.update(it) }
        }
        engine.finish()?.let { window?.update(it) }
        println("Read $lines lines.\n")
        println(engine.report())
        if (window == null) summarise(engine)
    }

    private fun runLive(engine: Engine, band: Band, sweepExe: String, lna: Int, vga: Int, gui: Boolean) {
        val cmd = listOf(
            sweepExe,
            "-f", "${band.sweepMinMHz}:${band.sweepMaxMHz}",
            "-w", BIN_HZ.toInt().toString(),
            "-l", lna.toString(),
            "-g", vga.toString(),
            "-a", "0",
        )
        println("Starting: ${cmd.joinToString(" ")}")
        println("Press Ctrl-C to stop.\n")

        val proc = try {
            ProcessBuilder(cmd).redirectErrorStream(false).start()
        } catch (e: Exception) {
            println("Could not start hackrf_sweep: ${e.message}")
            println("Pass the full path with --sweep, e.g.")
            println("  --sweep \"C:\\\\Program Files\\\\PothosSDR\\\\bin\\\\hackrf_sweep.exe\"")
            exitProcess(1)
        }

        Thread({
            proc.errorStream.bufferedReader().forEachLine { if (it.isNotBlank()) println("[hackrf] $it") }
        }, "hackrf-stderr").apply { isDaemon = true }.start()

        val window = if (gui) DesktopWindow(engine) else null
        Runtime.getRuntime().addShutdownHook(
            Thread {
                proc.destroy()
                engine.finish()
                println("\n" + engine.report())
            },
        )

        var lastPrint = 0L
        proc.inputStream.bufferedReader().forEachLine { line ->
            val res = engine.accept(line)
            if (res != null) {
                window?.update(res)
                val now = System.currentTimeMillis()
                if (window == null && now - lastPrint > 1000) {
                    lastPrint = now
                    val top = res.tracks.firstOrNull()
                    println(
                        "%-28s score %3d  hops %2d  %s".format(
                            res.threat.label, res.score, res.hopChannels,
                            top?.let {
                                "%.2f MHz %.1f MHz %s".format(Locale.US, it.centerMHz, it.bandwidthMHz, it.cls.short)
                            } ?: "",
                        ),
                    )
                }
            }
        }
        proc.waitFor()
    }

    /**
     * Exact-fidelity path: raw IQ through the same DSP the phone runs.
     *
     * The app visits each 20 MHz window about four times per 50 ms frame while
     * sweeping. A fixed-frequency capture delivers roughly 122 blocks in that
     * time, so taking all of them would give the peak statistic thirty times
     * more depth than the phone ever has. Four blocks are used per frame and
     * the rest of each 50 ms is skipped, which reproduces the phone's view
     * exactly.
     */
    private fun runIq(
        engine: Engine, freqMHz: Double, iqFile: String?, transferExe: String,
        lna: Int, vga: Int, gui: Boolean,
    ) {
        val proc: Process?
        val input: java.io.InputStream
        if (iqFile != null) {
            val f = File(iqFile)
            if (!f.isFile) { println("No such file: ${f.absolutePath}"); exitProcess(1) }
            println("Replaying IQ ${f.name} (${f.length() / 1_000_000} MB) at ${freqMHz} MHz")
            proc = null
            input = f.inputStream().buffered(1 shl 20)
        } else {
            val cmd = listOf(
                transferExe, "-r", "-",
                "-f", (freqMHz * 1e6).toLong().toString(),
                "-s", "20000000", "-a", "0",
                "-l", lna.toString(), "-g", vga.toString(),
            )
            println("Starting: ${cmd.joinToString(" ")}")
            println("Press Ctrl-C to stop.\n")
            proc = try {
                ProcessBuilder(cmd).start()
            } catch (e: Exception) {
                println("Could not start hackrf_transfer: ${e.message}")
                println("Pass the full path with --transfer")
                exitProcess(1)
            }
            Thread({
                proc.errorStream.bufferedReader().forEachLine { if (it.isNotBlank()) println("[hackrf] $it") }
            }, "hackrf-stderr").apply { isDaemon = true }.start()
            input = proc.inputStream.buffered(1 shl 20)
        }

        val dsp = IqProcessor()
        val window = if (gui) DesktopWindow(engine) else null
        val buf = ByteArray(IqProcessor.BLOCK_BYTES)
        var blockInFrame = 0
        var blocksSkipped = 0
        var frameMs = System.currentTimeMillis()
        var lastPrint = 0L

        if (proc != null) {
            Runtime.getRuntime().addShutdownHook(
                Thread { proc.destroy(); engine.finish(); println("\n" + engine.report()) },
            )
        }

        while (true) {
            if (!readFully(input, buf)) break
            if (blockInFrame < BLOCKS_PER_FRAME) {
                dsp.addBlock(buf, 0)
                blockInFrame++
                if (blockInFrame == BLOCKS_PER_FRAME) {
                    dsp.finishFrame()
                    frameMs += 50
                    val res = engine.pushFrame(dsp.avg, dsp.peak, dsp.firstBinHz(freqMHz * 1e6), dsp.binHz, frameMs)
                    window?.update(res)
                    val now = System.currentTimeMillis()
                    if (window == null && now - lastPrint > 1000) {
                        lastPrint = now
                        val top = res.tracks.firstOrNull()
                        println(
                            "%-28s score %3d  %s".format(
                                res.threat.label, res.score,
                                top?.let {
                                    "%.2f MHz  %.1f MHz  %s".format(Locale.US, it.centerMHz, it.bandwidthMHz, it.cls.short)
                                } ?: "",
                            ),
                        )
                    }
                }
            } else {
                blocksSkipped++
                if (blocksSkipped >= SKIP_PER_FRAME) { blocksSkipped = 0; blockInFrame = 0 }
            }
        }
        engine.finish()
        println()
        println(engine.report())
    }

    private fun readFully(ins: java.io.InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = ins.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun defaultTransferExe(): String =
        if (System.getProperty("os.name", "").startsWith("Windows")) "hackrf_transfer.exe" else "hackrf_transfer"

    /** Blocks used per 50 ms frame, matching the phone's sweep duty cycle. */
    private const val BLOCKS_PER_FRAME = 4
    /** Blocks discarded after each frame, so frames land 50 ms apart. */
    private const val SKIP_PER_FRAME = 118

    private fun summarise(engine: Engine) {
        println("Logs written. Send the whole output folder for analysis.")
    }

    private fun defaultSweepExe(): String =
        if (System.getProperty("os.name", "").startsWith("Windows")) "hackrf_sweep.exe" else "hackrf_sweep"

    private fun usage(): String = """
        DRISHTI LITE desktop test bench — runs the phone app's detector on a laptop.

          Live, with the HackRF plugged into this computer:
            drishti --live --band 2.4
            drishti --live --band 5.8

          Replay a capture made earlier:
            hackrf_sweep -f 2400:2500 -w 39062 -l 16 -g 20 -a 0 -r capture.csv
            drishti --file capture.csv --band 2.4

          Exact-fidelity test of one 20 MHz window (recommended for a VTX):
            drishti --iq --freq 5800 --band 5.8
            hackrf_transfer -r vtx.iq -f 5800000000 -s 20000000 -a 0 -l 16 -g 20 -n 200000000
            drishti --iq-file vtx.iq --freq 5800 --band 5.8

          Options:
            --band 2.4|5.8     band to scan              (default 2.4)
            --gui / --no-gui   waterfall window          (default: on for --live)
            --sweep <path>     path to hackrf_sweep      (default: on PATH)
            --out <dir>        log folder
            --lna <0-40>       IF gain                   (default 16)
            --vga <0-62>       baseband gain             (default 20)
    """.trimIndent()
}
