import android.content.Context
import com.drishti.lite.core.*
import java.io.File

class TestCtx(private val root: File) : Context() {
    override fun getSystemService(n: String?): Any? = null
    override fun getExternalFilesDir(t: String?): File = root
}

fun main() {
    var fails = 0
    fun check(ok: Boolean, what: String) { println((if (ok) "[PASS] " else "[FAIL] ") + what); if (!ok) fails++ }

    val root = File("/tmp/drishti_sessions").apply { deleteRecursively(); mkdirs() }
    val ctx = TestCtx(root)
    val s = ScanSettings(bandMode = BandMode.AUTO)
    val log = SessionLog.start(ctx, "0.4.0-test", "Board ID: 4 (HackRF One r9)", s)
    check(log != null, "session folder created with headers")
    if (log == null) return

    val t0 = System.currentTimeMillis()
    val peak = FloatArray(2137) { -70f + (it % 13) }
    val avg = FloatArray(2137) { -75f }
    val floor = FloatArray(2137) { -76f }
    val track = Track(
        id = 7, centerMHz = 5800.123, bandwidthMHz = 7.84, peakDb = -41.2f, excessDb = 19.3f,
        presence = 1f, burstiness = 5.7f, steadinessDb = 1.1f, cls = SignalClass.FPV_VIDEO,
        confirmed = true, firstSeenMs = t0 - 4200, lastSeenMs = t0, score = 89,
    )
    // 200 frames, 3 signals each, spectrum every 500 ms
    for (i in 0 until 200) {
        val now = t0 + i * 50
        log.frame(now, Band.B58, Threat.ALERT, 89, 0, 3, -74.5f, 52f, 16, 24)
        repeat(3) { log.event(now, Band.B58, track.copy(id = it), Threat.ALERT, 0, 28.61, 77.21) }
        log.spectrum(now, Band.B58, 5725e6, 39062.5, peak, avg, floor)
    }
    log.note(t0 + 10_000, "scan stopped")
    log.close()

    val dir = log.dir
    val frames = File(dir, "frames.csv").readLines()
    val events = File(dir, "events.csv").readLines()
    val spec = File(dir, "spectrum.csv").readLines()
    val meta = File(dir, "meta.txt").readText()
    println("\n  frames=${frames.size} events=${events.size} spectrum=${spec.size} bytes=${log.bytesWritten}")

    check(frames.size >= 200, "every frame logged (${frames.size - 1} data rows)")
    check(events.size >= 600, "every signal logged every frame (${events.size - 1} rows)")
    check(spec.size >= 60, "spectrum snapshots written (${spec.size - 1} rows)")
    check(meta.contains("0.4.0-test") && meta.contains("HackRF One r9"), "meta.txt records build and receiver")
    check(frames[0].startsWith("frame,t_ms,iso,band,threat"), "frames.csv header")
    check(events[0].contains("steadiness_db,burstiness_db,presence,class"), "events.csv carries the classifier inputs")

    // the spectrum row must be parseable and the right length
    val row = spec.first { it.startsWith("1") || it.contains(",PEAK,") }
    val parts = row.split(",")
    check(parts.size == 8 + SessionLog.POINTS, "spectrum row has ${SessionLog.POINTS} values (got ${parts.size - 8})")
    check(parts[4] == "PEAK" || parts[4] == "AVG" || parts[4] == "FLOOR", "spectrum row tagged PEAK/AVG/FLOOR")
    check(parts.drop(8).all { it.toFloatOrNull() != null }, "every spectrum value parses as a number")
    val kinds = spec.drop(1).mapNotNull { it.split(",").getOrNull(4) }.toSet()
    check(kinds.containsAll(setOf("PEAK", "AVG", "FLOOR")), "all three traces present: $kinds")

    // one event row, fully parsed
    val e = events[1].split(",")
    check(e.size == 20, "event row has 20 fields (got ${e.size})")
    check(e[12] == "FPV-VIDEO" && e[13] == "89", "class and score recorded (${e[12]}, ${e[13]})")
    check(e[18].startsWith("28.61"), "GPS recorded")
    check(frames.any { it.startsWith("#") }, "notes (band switches, start/stop) recorded")

    val zip = SessionLog.zipFolder(dir)
    check(zip != null && zip.length() > 1000, "session zips for sharing (${zip?.length()} bytes)")

    println(if (fails == 0) "\nALL SESSION LOG TESTS PASSED" else "\n$fails FAILED")
    if (fails > 0) kotlin.system.exitProcess(1)
}
