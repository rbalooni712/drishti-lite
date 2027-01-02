package com.drishti.lite.core

import android.content.Context
import com.drishti.lite.BuildConfig
import android.content.Intent
import android.hardware.usb.UsbDeviceConnection
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import com.drishti.lite.core.gnss.GnssMonitor
import com.drishti.lite.core.rid.RidHistory
import com.drishti.lite.core.rid.OpenDroneId
import com.drishti.lite.core.sig.Evidence
import com.drishti.lite.core.sig.SigMatch
import com.drishti.lite.core.gnss.GnssWatch
import com.drishti.lite.core.rid.Cooperation
import com.drishti.lite.core.rid.FusionState
import com.drishti.lite.core.rid.Fusion
import com.drishti.lite.core.rid.GeoFix
import com.drishti.lite.core.rid.RidResult
import com.drishti.lite.core.rid.RidScanner
import com.drishti.lite.core.confirm.DroneIdHunter
import com.drishti.lite.core.confirm.SideBandHunter
import com.drishti.lite.core.df.DirectionFinder
import com.drishti.lite.core.df.HeadingSensor
import com.drishti.lite.core.df.Triangulation
import com.drishti.lite.core.confirm.DwellPlanner
import com.drishti.lite.core.confirm.FpvConfirmer
import com.drishti.lite.core.confirm.RcConfirmer
import com.drishti.lite.core.confirm.ThreatRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt



/** One display frame: spectrum already cropped to the band and reduced to screen width. */
class SpectrumFrame(
    val minHz: Double,
    val maxHz: Double,
    val avg: FloatArray,
    val peak: FloatArray,
    val floor: FloatArray,
    val thresholdDb: Float,
    val refDb: Float,
    val threat: Threat,
    val band: Band,
)

/**
 * App-wide controller (singleton). Owns the USB connection, the native
 * engine, the detector, logging and alerts. UI and service observe [state],
 * [frames] and [settings].
 */
object ScanController {
    private const val TAG = "Drishti"
    private const val DISPLAY_POINTS = 1024

    private lateinit var app: Context
    private lateinit var usb: HackRfUsb
    lateinit var log: DetectionLog
        private set
    private lateinit var alerts: Alerts
    private lateinit var location: LocationTracker

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pollJob: Job? = null
    private var connection: UsbDeviceConnection? = null
    private var startAfterOpen = false
    /**
     * One detector per band. Each keeps its own learned noise floor, so AUTO
     * can switch bands without throwing away what it has learned and spending
     * a second or two re-learning every time.
     */
    private var ridScanner: RidScanner? = null
    private var gnss: GnssMonitor? = null

    /**
     * Where all three engines converge. The spectrum, the Remote ID receiver
     * and the signature matcher each emit into this; the bus fixes the
     * confidence of each by event type, so nothing can be promoted beyond what
     * its sensor actually established.
     */
    val detections = DetectionBus()

    /** Which aircraft have been here before, keyed by UAS ID. */
    val aircraftHistory = RidHistory()

    private var lastSnapshotMs = 0L
    private var summaryBuilder: ScanSummaryBuilder? = null

    /** Networks already announced, so one drone gives one popup. */
    /**
     * Last time each announced network or aircraft was seen. A key is announced
     * again once it has been gone for ANNOUNCE_AGAIN_MS: the old set was never
     * cleared, so a drone tested once, switched off and flown again later in
     * the same session never raised a second popup.
     */
    private val announcedNetworks = HashMap<String, Long>()

    /** True the first time [key] is seen, or the first time after an absence. */
    private fun firstSighting(key: String, now: Long): Boolean = synchronized(announcedNetworks) {
        val last = announcedNetworks[key]
        announcedNetworks[key] = now
        last == null || now - last > ANNOUNCE_AGAIN_MS
    }

    /** Analog FPV video on the spare radio, while the other keeps sweeping. */
    val videoWatch = VideoWatch(scope)

    /** Decoded aircraft positions, for KML/GPX review after the fact. */
    val trackExport = TrackExport()

    /** Level and bandwidth history per contact, for "is it coming closer". */
    val trails = ContactTrail()

    /**
     * One attached HackRF, pinned to a band.
     *
     * The supported setup is two radios on a powered hub - one on a 2.4 GHz
     * antenna, one on 5.8 - so both bands are watched at the same moment
     * rather than AUTO alternating and leaving each blind half the time.
     *
     * Everything that used to be a local in the polling loop lives here
     * instead, because each radio needs its own copy: its own bin count and
     * buffers (the two bands have different widths), its own byte and sweep
     * counters, and its own stall-recovery state, since one radio can die
     * while the other keeps running.
     */
    private class Radio(val dev: Int, var band: Band) {
        /** Elapsed-realtime when this radio next leaves the sweep to confirm something. */
        var nextDwellAt = 0L
        /** A carrier that locked once and is waiting for its second look. */
        var fpvChase: Double? = null
        /** Dwells taken so far, for interleaving DroneID looks with the others. */
        var dwellSeq = 0L
        /** Every sweep track, confirmed or not: the FPV look's candidates. */
        var lastTracks: List<Track> = emptyList()
        var bins = 0
        var avg = FloatArray(0)
        var peak = FloatArray(0)
        val stats = LongArray(8)
        var lastBytes = 0L
        var lastSweeps = 0L
        var mbPerSec = 0f
        var sweepsPerSec = 0f
        var deadSince = 0L
        var lastRecoverAt = 0L
        var recoverTries = 0
        var serial: String = ""
        var connection: UsbDeviceConnection? = null
    }

    /** Attached radios, in the order the USB layer enumerated them. */
    private val radios = mutableListOf<Radio>()

    /** True once a second radio is open; the UI drops the band switch then. */
    val dualBand: Boolean get() = radios.size >= 2

    private val detectors = mapOf(Band.B24 to Detector(Band.B24), Band.B58 to Detector(Band.B58))
    private fun detector(b: Band) = detectors.getValue(b)
    private var bandSwitchAtMs = 0L

    private val _state = MutableStateFlow(ScanState())
    val state: StateFlow<ScanState> = _state
    // One frame flow per band. With two radios both fill at once, so the
    // waterfall for either band is live whichever one the operator is looking
    // at - and switching the view no longer retunes anything.
    private val _frames24 = MutableStateFlow<SpectrumFrame?>(null)
    private val _frames58 = MutableStateFlow<SpectrumFrame?>(null)

    /**
     * The newest frame from ANY radio, whichever band it came from.
     *
     * WaterfallView keeps one history per band and filters this stream itself
     * - `if (f.band == band) push(f)` - so it needs every band to come
     * through here. Aliasing this to the 2.4 GHz flow alone, as the first
     * dual-radio build did, meant no 5.8 GHz frame ever reached its waterfall
     * and that display stayed blank for ever.
     */
    private val _frames = MutableStateFlow<SpectrumFrame?>(null)
    val frames: StateFlow<SpectrumFrame?> = _frames

    fun framesFor(band: Band): StateFlow<SpectrumFrame?> =
        if (band == Band.B58) _frames58 else _frames24

    private fun frameFlow(band: Band): MutableStateFlow<SpectrumFrame?> =
        if (band == Band.B58) _frames58 else _frames24
    private val _settings = MutableStateFlow(ScanSettings())
    val settings: StateFlow<ScanSettings> = _settings

    @Volatile
    private var initialised = false
    private var lastAlertMs = 0L
    /** Current baseband gain; auto gain moves this, the user sets it in Advanced. */
    @Volatile private var vgaNow = 20
    private var lastAgcMs = 0L
    /** Records everything from START for later analysis. */
    @Volatile private var session: SessionLog? = null
    private var lastOngoingMs = 0L

    /** How often the panels and the Remote ID watch are refreshed. */
    private const val SNAPSHOT_MS = 500L

    /**
     * How often the phone's own receivers are examined. Independent of the
     * sweep, and slow enough to cost nothing: the Wi-Fi scan itself is paced
     * separately by WifiScanPacer against Android's own quota.
     */
    /** Gone this long, a network, aircraft or controller is announced afresh. */
    // Confirming looks (see rcDwell / fpvDwell).
    // 0.8 s of sweep after a retune is enough for the waterfall and for
    // the sweep to nominate; 2 s between looks gives RC a look roughly every
    // 2.3 s on 2.4 GHz instead of every 8 s, which is what made the first
    // confirmation take minutes.
    private const val FIRST_DWELL_MS = 800L
    private const val DWELL_GAP_MS = 2_000L
    private const val CHASE_GAP_MS = 400L
    /** Just over FpvConfirmer.MIN_SPAN_MS, so the second lock can count. */
    private const val FPV_CHASE_GAP_MS = 900L
    /** How long AUTO stays on 5.8 GHz to finish that second look. */
    private const val FPV_CHASE_HOLD_MS = 2_000L
    private const val RC_DWELL_S = 0.150
    private const val RC_RATE_HZ = 20_000_000
    private const val RC_RATE_FALLBACK_HZ = 10_000_000
    private const val RC_MAX_EMITTERS = 8
    private const val RC_CHASE_DWELLS = 2
    // 20 Msps: at 8 Msps the white end of a carrier nominated 1.5 MHz off
    // centre aliased past +4 MHz and read as sync, so it never locked.
    private const val FPV_RATE_HZ = 20_000_000
    private const val FPV_LOOK_MS = 450L
    private const val DID_BEACON_KEY = "did:beacon"
    /** One dwell in this many is a side look (1.2 GHz / sub-GHz); every other one while a side band is promising. */
    private const val SIDE_EVERY = 4L
    private const val SUB_RC_KEY = "rc:sub"
    /** Air time + USB + margin for one DroneID capture. */
    private const val DID_DEADLINE_MS = 1_400L
    private const val ANNOUNCE_AGAIN_MS = 120_000L
    private const val RECEIVER_TICK_MS = 1_500L

    /**
     * How many times to restart a silent sweep before giving up and saying so.
     * Enough to ride out a one-off USB glitch, few enough that a genuinely
     * dead radio is reported in about twenty seconds rather than retrying for
     * ever.
     */
    private const val MAX_RECOVER_TRIES = 4

    private const val LOG_MIN_SCORE = 30
    private const val RELOG_MS = 60_000L
    private const val REPEAT_ALERT_MS = 25_000L

    // Auto gain window, in dBm at the detector output.
    private const val OVERLOAD_DBM = -22f
    private const val HIGH_DBM = -30f
    private const val LOW_DBM = -58f
    private const val VGA_MIN = 8
    private const val VGA_MAX = 44

    fun init(context: Context) {
        if (initialised) return
        synchronized(this) {
            if (initialised) return
            app = context.applicationContext
            usb = HackRfUsb(app)
            log = DetectionLog(app)
            alerts = Alerts(app)
            location = LocationTracker(app)
            // Remote ID listens on the phone's own Bluetooth and Wi-Fi, so it
            // runs whether or not the HackRF is plugged in, and costs nothing
            // when no aircraft is broadcasting.
            ridScanner = RidScanner(app).also {
                if (_settings.value.remoteIdEnabled) it.start()
            }
            // On its own clock, so it works with the HackRF unplugged.
            startReceiverWatch()
            // The phone's own satellites. GPS jamming often travels with a
            // drone incursion, and is worth reporting in its own right.
            gnss = GnssMonitor(app) {
                location.last?.let {
                    GnssMonitor.FixSnapshot(it.latitude, it.longitude, it.accuracy, it.speed)
                }
            }.also { m ->
                m.onHits = { hits ->
                    val h = hits.first()
                    hits.forEach { detections.emit(DetectionEvent.GnssDisturbance(System.currentTimeMillis(), it)) }
                    _state.update { st ->
                        st.copy(
                            popup = AlertPopup(
                                Threat.WARNING,
                                GnssWatch.headline(h),
                                h.detail + "\n\n" + GnssWatch.CAVEAT,
                                System.currentTimeMillis(),
                            ),
                        )
                    }
                }
                m.start()
            }
            _settings.value = SettingsStore.load(app)
            usb.watchDetach { onDetached() }
            initialised = true
        }
    }

    fun alertsHelper(): Alerts = alerts

    // ------------------------------------------------------------------ USB --

    fun connect(autoStart: Boolean = false) {
        if (radios.any { NativeBridge.nativeIsOpen(it.dev) }) {
            if (autoStart) startLive()
            return
        }
        val dev = usb.findDevice()
        if (dev == null) {
            msg("HackRF not found. Check the PortaPack is in HackRF mode and the USB-C cable is firmly in at both ends.")
            return
        }
        startAfterOpen = autoStart
        if (!usb.hasPermission(dev)) {
            msg("Allow USB access in the Android dialog…")
            usb.requestPermission(dev) { granted ->
                if (granted) openDevice() else msg("USB permission denied. Tap Connect to try again.")
            }
            return
        }
        openDevice()
    }

    private fun openDevice() {
        scope.launch(Dispatchers.IO) {
            val found = usb.findDevices()
            if (found.isEmpty()) { msg("HackRF disappeared."); return@launch }

            closeRadios()
            val wanted = _settings.value.bandAssignment
            found.take(NativeBridge.MAX_DEVICES).forEachIndexed { i, dev ->
                val r0 = NativeBridge.nativeInit(i)
                if (r0 != 0) {
                    msg("libusb init failed on radio $i: ${NativeBridge.nativeErrorName(r0)}")
                    return@forEachIndexed
                }
                val conn = usb.open(dev) ?: run {
                    msg("Android could not open radio $i.")
                    return@forEachIndexed
                }
                val r = NativeBridge.nativeOpen(i, conn.fileDescriptor)
                if (r != 0) {
                    conn.close()
                    msg("Opening radio $i failed: ${NativeBridge.nativeErrorName(r)} ($r)")
                    return@forEachIndexed
                }
                val serial = runCatching { dev.serialNumber ?: "" }.getOrDefault("")

                // Which antenna is on which radio.
                //
                // There is no way to read it. An antenna is a passive piece
                // of metal with no electrical identity, and the HackRF cannot
                // report what is screwed onto its SMA connector. So this is
                // remembered, not detected.
                //
                // Remembered BY SERIAL NUMBER, because the USB enumeration
                // order comes from the bus path and changes the moment the
                // two radios swap hub ports. An assignment stored by index
                // would transpose the bands after an innocent re-cabling and
                // the only symptom would be a waterfall that looked wrong.
                //
                // Until the operator confirms one with SWAP, the first radio
                // is assumed to be 2.4 GHz. That is a guess and nothing more.
                val known = _settings.value.band24Serial
                val band = when {
                    found.size < 2 -> _state.value.activeBand
                    known.isNotEmpty() && serial == known -> Band.B24
                    known.isNotEmpty() && serial.isNotEmpty() -> Band.B58
                    wanted -> if (i == 0) Band.B24 else Band.B58
                    else -> if (i == 0) Band.B58 else Band.B24
                }
                val radio = Radio(i, band)
                radio.connection = conn
                radio.serial = serial
                radios += radio
            }

            if (radios.isEmpty()) return@launch
            connection = radios.first().connection
            val info = radios.joinToString("\n\n") { r ->
                "RADIO ${r.dev} - ${r.band.label}\n" + NativeBridge.nativeInfo(r.dev)
            }
            Log.i(TAG, "HackRF opened:\n$info")
            _state.update {
                it.copy(
                    deviceOpen = true,
                    deviceInfo = info,
                    radioCount = radios.size,
                    message = if (radios.size >= 2) {
                        "Two HackRFs connected - 2.4 and 5.8 GHz watched together."
                    } else {
                        "HackRF connected."
                    },
                )
            }
            if (startAfterOpen) {
                startAfterOpen = false
                withContext(Dispatchers.Main) { startLive() }
            }
        }
    }

    /** Close every open radio and forget them. */
    private fun closeRadios() {
        for (r in radios) {
            runCatching { NativeBridge.nativeStop(r.dev) }
            runCatching { NativeBridge.nativeClose(r.dev) }
            runCatching { r.connection?.close() }
        }
        radios.clear()
    }

    /**
     * Swap which radio is treated as 2.4 GHz and which as 5.8.
     *
     * Needed because nothing readable over USB says which antenna is attached
     * to which radio. If the bands look transposed - 5.8 GHz traffic showing
     * on the 2.4 waterfall - one tap fixes it, and the choice is persisted.
     */
    fun swapBands() {
        if (radios.size < 2) return
        for (r in radios) r.band = if (r.band == Band.B24) Band.B58 else Band.B24
        // Record WHICH RADIO, by serial, now carries the 2.4 GHz antenna, so
        // the answer survives replugging into different ports.
        val on24 = radios.firstOrNull { it.band == Band.B24 }
        updateSettings {
            it.copy(
                bandAssignment = !it.bandAssignment,
                band24Serial = on24?.serial.orEmpty(),
            )
        }
        val s = _settings.value
        for (r in radios) tuneRadio(r, s)
        msg(
            if (on24?.serial.isNullOrEmpty()) {
                "Antennas swapped: radio 0 is now ${radios[0].band.label}."
            } else {
                "Antennas swapped and remembered for this radio."
            },
        )
    }

    fun disconnect() {
        stop()
        closeRadios()
        connection?.close()
        connection = null
        _state.update { it.copy(deviceOpen = false, deviceInfo = "", message = "HackRF disconnected.") }
    }

    private fun onDetached() {
        Log.w(TAG, "USB detached")
        val wasLive = _state.value.mode == Mode.LIVE
        stop()
        closeRadios()
        connection?.close()
        connection = null
        _state.update {
            it.copy(
                deviceOpen = false, deviceInfo = "",
                message = if (wasLive) "HackRF UNPLUGGED while scanning! Reconnect and press Start." else "HackRF unplugged.",
            )
        }
        if (wasLive) alerts.fire(Threat.WARNING, "HackRF disconnected — scanning stopped", _settings.value)
    }

    // ------------------------------------------------------------ scanning --

    /** Must be called from the foreground (UI) because it starts a foreground service. */
    /** Must be called from the foreground (UI) because it starts a foreground service. */
    fun startLive() {
        if (radios.none { NativeBridge.nativeIsOpen(it.dev) }) {
            connect(autoStart = true)
            return
        }
        val s = _settings.value
        // A fresh summary for each scan; the previous one stays on screen until
        // this one replaces it.
        summaryBuilder = ScanSummaryBuilder(System.currentTimeMillis())
        _state.update { it.copy(summary = null) }
        val band = s.bandMode.startBand()
        stopPolling()
        if (!tune(band, s)) return
        detectors.values.forEach { it.reset() }
        session?.close()
        session = SessionLog.start(app, BuildConfig.VERSION_NAME, _state.value.deviceInfo, s)
        session?.note(System.currentTimeMillis(), "scan started, band switch ${s.bandMode.label}")
        runCatching { ContextCompat.startForegroundService(app, Intent(app, ScanService::class.java)) }
            .onFailure { Log.e(TAG, "foreground service start failed", it) }
        location.start()
        _state.update {
            it.copy(
                mode = Mode.LIVE, activeBand = band, replayName = "", sessionName = session?.dir?.name ?: "",
                message = if (s.bandMode == BandMode.AUTO) "Watching both bands, ${s.autoDwellSeconds}s each" else "Scanning ${band.label}",
            )
        }
        startPolling()
    }

    /** Points the receiver at [band]. Returns false (and reports) on failure. */
    /** Point one radio at its band and start it sweeping. */
    private fun tuneRadio(radio: Radio, s: ScanSettings): Boolean {
        val r = NativeBridge.nativeStartSweep(
            radio.dev, radio.band.sweepMinMHz, radio.band.sweepMaxMHz,
            s.lnaGain, vgaNow, s.biasTee, s.fftsPerBlock,
        )
        if (r != 0) {
            msg("Radio ${radio.dev} start failed: ${NativeBridge.nativeErrorName(r)} ($r)")
            return false
        }
        radio.bins = 0
        radio.deadSince = 0L
        radio.recoverTries = 0
        radio.nextDwellAt = maxOf(radio.nextDwellAt, SystemClock.elapsedRealtime() + FIRST_DWELL_MS)
        return true
    }

    /**
     * Put every radio on the air.
     *
     * With two, each keeps its own band permanently and nothing alternates -
     * so the eight-second AUTO dwell, and the teardown-and-rebuild it costs,
     * simply does not happen. [band] then only selects which waterfall is on
     * screen. With one radio the old behaviour is unchanged.
     */
    private fun tune(band: Band, s: ScanSettings): Boolean {
        if (radios.isEmpty()) return false
        if (radios.size == 1) {
            radios[0].band = band
            val ok = tuneRadio(radios[0], s)
            if (ok) bandSwitchAtMs = SystemClock.elapsedRealtime() + s.autoDwellSeconds * 1000L
            return ok
        }
        // Two radios: both run continuously, so there is no band switch to schedule.
        bandSwitchAtMs = 0L
        var any = false
        for (r in radios) if (tuneRadio(r, s)) any = true
        return any
    }

    fun startReplay(file: File) {
        stop()
        val s = _settings.value
        // Replay feeds radio 0's engine; a recording came from one radio.
        val r = NativeBridge.nativeStartReplay(0, file.absolutePath, true, s.fftsPerBlock)
        if (r != 0) {
            msg("Replay failed: ${NativeBridge.nativeErrorName(r)}")
            return
        }
        detectors.values.forEach { it.reset() }
        _state.update { it.copy(mode = Mode.REPLAY, activeBand = s.bandMode.startBand(), message = "Replaying ${file.name} (loop)", replayName = file.name) }
        startPolling()
    }

    /** Copies a user-picked file to cache, then replays it. */
    fun startReplay(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            val dst = File(app.cacheDir, "replay.drs")
            val ok = runCatching {
                app.contentResolver.openInputStream(uri)!!.use { input -> dst.outputStream().use { input.copyTo(it, 1 shl 20) } }
            }.isSuccess
            withContext(Dispatchers.Main) {
                if (ok) startReplay(dst) else msg("Could not read the selected file.")
            }
        }
    }

    /** The satellite watch's latest reading, for the UI. */
    fun gnssState(): com.drishti.lite.core.gnss.GnssState =
        gnss?.state ?: com.drishti.lite.core.gnss.GnssState()

    /** Whether the satellite watch is running. */
    fun gnssAvailable(): Boolean = gnss?.available == true

    /** Whether Remote ID is actually being received right now. */
    fun remoteIdAvailable(): Boolean = ridScanner?.available == true

    /**
     * The slow path: Remote ID, fusion and the panel snapshots.
     *
     * Runs at [SNAPSHOT_MS] rather than on every sweep frame. Nothing here is
     * needed at twenty hertz - an aircraft broadcasts about once a second and a
     * Wi-Fi scan arrives every thirty - so running it with the sweep only
     * competed with the waterfall for the main thread.
     */
    private fun maybeSnapshot(res: DetectorResult) {
        val now = System.currentTimeMillis()
        if (now - lastSnapshotMs < SNAPSHOT_MS) return
        lastSnapshotMs = now

        val matches = ridScanner?.signatureMatches(now) ?: emptyList()
        val rid = pollRemoteId(res.tracks, matches)
        publishDetections(res, rid, matches, now)
        summaryBuilder?.observe(res.tracks, rid, matches, now)
        trackExport.observe(rid.contacts, now)
        for (t in res.tracks) {
            if (!t.confirmed) continue
            trails.record(
                ContactTrail.keyOf(t),
                ContactTrail.Sample(
                    atMs = now, excessDb = t.excessDb, peakDb = t.peakDb,
                    bandwidthMHz = t.bandwidthMHz, centreMHz = t.centerMHz,
                    distanceM = rid.contacts.firstOrNull()?.distanceM,
                ),
            )
        }
        // Tie an identity to a sweep track where the beacon gave a channel, so
        // the summary counts one drone rather than two things.
        for (c in rid.contacts) {
            val m = matches.firstOrNull { it.label != null && it.label == c.networkName }
            summaryBuilder?.link(c, m?.frequencyMHz, m?.channelWidthMHz, res.tracks)
        }
        val fused = Fusion.assess(res.tracks, rid, ridScanner?.available == true, matches)
        val rows = detections.recent(now)
        // Rounded to about a metre so a phone lying still does not make the
        // state unequal - and the map redraw - on every snapshot.
        val fix = if (::location.isInitialized) location.last else null
        val me = fix?.let { MapPoint(roundTo(it.latitude), roundTo(it.longitude)) }
        val meAcc = fix?.takeIf { it.hasAccuracy() }?.accuracy?.roundToInt()
        val mapTrails = trackExport.recent().mapValues { (_, pts) ->
            pts.map { p -> MapPoint(roundTo(p.lat), roundTo(p.lon)) }
        }
        _state.update {
            it.copy(
                tracks = res.tracks,
                rid = rid,
                fusion = fused,
                me = me,
                meAccuracyM = meAcc,
                mapTrails = mapTrails,
                detectionRows = rows,
                historyRows = aircraftHistory.records(now),
                // Only what a radio actually received, and only what may
                // honestly be called a detection.
                frontline = rows.filter { e -> e.event.confidence.rank >= Confidence.PROBABLE.rank },
            )
        }
    }

    /**
     * Puts this frame's findings on the bus.
     *
     * Each sensor's output goes in as its own event type, and the type decides
     * the confidence. A spectrum track is an observation whatever its strength;
     * a decoded aircraft is confirmed; a signature match is routed by the
     * grade of its evidence, so a network merely named like a drone becomes an
     * observation and never a detection.
     */
    private fun publishDetections(
        res: DetectorResult,
        rid: RidResult,
        matches: List<SigMatch>,
        now: Long,
    ) {
        for (t in res.tracks) {
            if (t.confirmed) detections.emit(DetectionEvent.RfSignal(now, t))
        }
        for (c in rid.contacts) {
            detections.emit(DetectionEvent.Aircraft(now, DetectionEvent.sourceOf(c), c))
            aircraftHistory.observe(c, now)
        }
        // Aircraft found by behaviour rather than by name.
        ridScanner?.behaviour?.assess(now, res.tracks)?.forEach { f ->
            detections.emit(DetectionEvent.DroneLikeNetwork(now, f))
        }
        matches.forEach { m ->
            // Hand the matching sweep track across. When the phone's radio
            // names a drone on a channel the sweep is also measuring, the two
            // become one detection with a real frequency and bandwidth behind
            // it, instead of a name with nothing under it.
            val measured = Correlate.trackFor(m.frequencyMHz, m.channelWidthMHz, res.tracks)
            detections.emit(
                DetectionEvent.fromSignature(m, now, wifi = m.frequencyMHz != null, measured = measured),
            )
        }
    }

    /** How a track's level has moved lately: closing, holding or opening. */
    fun trendOf(track: Track): Pair<ContactTrail.Trend, Float> {
        val key = ContactTrail.keyOf(track)
        return trails.trend(key) to trails.trendDb(key)
    }

    /**
     * Watches the phone's own receivers on their own clock.
     *
     * This exists because every Wi-Fi and Remote ID detection used to run
     * inside maybeSnapshot(), which is called from the sweep frame loop. Three
     * consequences, all of which the operator reported as "the drone is in my
     * Wi-Fi list but not in the app":
     *
     *  - with the HackRF unplugged or stopped, no Wi-Fi detection ran at all;
     *  - in AUTO the band switch clears the track list, so for the whole 5.8
     *    GHz dwell there was nothing on 2.4 to correlate against;
     *  - and the behavioural path REQUIRES a track on the same channel, so a
     *    2.4 GHz drone was structurally undetectable half the time.
     *
     * Identity evidence - a catalog name, a registered maker block, a decoded
     * payload - does not need the sweep to agree. It is a reception by the
     * phone's own radio and it is reported here on its own merit. The
     * behavioural path keeps its sweep gate, because that gate is the only
     * thing separating an aircraft from a passing phone hotspot.
     */
    private fun startReceiverWatch() {
        receiverJob?.cancel()
        receiverJob = scope.launch {
            while (isActive) {
                delay(RECEIVER_TICK_MS)
                // Age every threat on every tick, whatever else is switched
                // off, so COASTING and LOST happen on time.
                runCatching { publishThreats(System.currentTimeMillis()) }
                val scanner = ridScanner ?: continue
                if (!_settings.value.remoteIdEnabled) continue
                runCatching {
                    val now = System.currentTimeMillis()
                    // Ask Android for a fresh scan. Paced internally against
                    // the platform's four-per-two-minutes quota.
                    scanner.pumpWifiScan(now)

                    // THE DIRECT PATH. A network whose name carries a maker's
                    // word is a drone, full stop - checked first, before any
                    // catalog, score or sweep correlation can intervene, and
                    // announced once per network.
                    // THE DIRECT PATH, as asked: every network in the phone's own
                    // Wi-Fi list whose name or address marks it as a drone is a
                    // DRONE threat, with its name and frequency. The registry
                    // announces it once and holds it while scans keep seeing it.
                    for (net in scanner.namedDroneNetworks(now)) {
                        val ch = ThreatRegistry.wifiChannel(net.frequencyMHz.toDouble())
                        observeThreat(
                            "wifi:" + net.bssid, ThreatRegistry.Role.DRONE, ThreatRegistry.Source.WIFI,
                            net.ssid, net.frequencyMHz.toDouble(),
                            "Wi-Fi" + (ch?.let { " channel $it" } ?: "") + " · %d dBm".format(Locale.US, net.rssi),
                            net.seenMs,
                        )
                    }
                    // Whatever the sweep last saw, if anything. An empty list
                    // is fine: identity evidence does not depend on it.
                    val tracks = _state.value.tracks
                    val matches = scanner.signatureMatches(now)
                    for (m in matches) {
                        detections.emit(
                            DetectionEvent.fromSignature(
                                m, now, wifi = m.frequencyMHz != null,
                                measured = Correlate.trackFor(m.frequencyMHz, m.channelWidthMHz, tracks),
                            ),
                        )
                    }
                    scanner.behaviour.assess(now, tracks).forEach { f ->
                        detections.emit(DetectionEvent.DroneLikeNetwork(now, f))
                    }
                    // pollRemoteId owns the popup decision, so the alert is
                    // raised in exactly one place whichever clock found it.
                    // Decoded OcuSync frames join the Remote ID picture, so the
                    // drone, its pilot and its trail land on the map.
                    while (true) {
                        val rec = pendingOcuSync.poll() ?: break
                        scanner.tracker.onAdvert(
                            "ocusync:" + rec.serial, ocuSyncMessages(rec), com.drishti.lite.core.rid.RidTransport.SDR,
                            null, now, com.drishti.lite.core.rid.RidProtocol.DJI,
                        )
                    }
                    val rid = pollRemoteId(tracks, matches)
                    for (c in rid.contacts) {
                        // Already counted as did:<serial> by the DroneID look.
                        if (c.transports == setOf(com.drishti.lite.core.rid.RidTransport.SDR)) continue
                        val wifiKey = "wifi:" + c.key
                        val key = if (synchronized(threatLock) { wifiKey in threatRegistry.keys() }) wifiKey else "rid:" + c.key
                        val cLat = c.lat; val cLon = c.lon
                        if (cLat != null && cLon != null) {
                            feedMotionRange(key, cLat, cLon, now)
                            synchronized(motionLock) {
                                motion.addFix(key, now, cLat, cLon)
                                c.speedMps?.let { sp -> motion.setBroadcast(key, sp, c.headingDeg) }
                            }
                        }
                        val name = c.model ?: c.maker?.let { "$it drone" } ?: c.uasId ?: "Remote ID drone"
                        val where = c.distanceM?.let { d -> "%.0f m".format(Locale.US, d) + (c.bearingDeg?.let { " " + com.drishti.lite.core.rid.Geo.compass(it) } ?: "") }
                        observeThreat(
                            key, ThreatRegistry.Role.DRONE, ThreatRegistry.Source.REMOTE_ID, name, 0.0,
                            listOfNotNull("Remote ID", where).joinToString(" · "), c.lastSeenMs,
                        )
                    }
                    publishThreats(now)
                    _state.update {
                        it.copy(
                            rid = rid,
                            frontline = detections.detections(now),
                            detectionRows = detections.recent(now),
                            receiverStatus = scanner.statusLine(now),
                            wifiBlocked = scanner.wifiBlockedReason(),
                            droneNetworks = scanner.namedDroneNetworks(now).map { it.ssid },
                        )
                    }
                }
            }
        }
    }

    private var rcAnnounced = false
    private var lastRcSeenMs = 0L

    private var receiverJob: Job? = null

    /** What to tell the user about how fast Wi-Fi contacts refresh. */
    fun wifiPaceAdvice(): String? = ridScanner?.wifiPaceAdvice()

    /** Why it is not, when it is not, for the UI to say so plainly. */
    fun remoteIdReason(): String? = ridScanner?.unavailableReason ?: "Remote ID watch not started"

    /** Starts the Remote ID watch again, after permissions have been granted. */
    fun restartRemoteId() {
        ridScanner?.let {
            it.stop()
            if (_settings.value.remoteIdEnabled) it.start()
        }
    }

    /**
     * Turns the Remote ID engine on or off.
     *
     * The one control that separates the radios from the sweep: with this off,
     * no Bluetooth or Wi-Fi scanning happens at all and only the HackRF path
     * runs.
     */
    fun setRemoteIdEnabled(on: Boolean) {
        updateSettings { it.copy(remoteIdEnabled = on) }
        ridScanner?.let { if (on) it.start() else it.stop() }
        if (!on) _state.update { it.copy(rid = RidResult(), frontline = emptyList(), fusion = null) }
    }

    /**
     * Updates the Remote ID watch and raises its own alerts.
     *
     * These alerts are independent of the spectrum: an aircraft can be inside
     * the perimeter and broadcasting its identity while the sweep is looking at
     * the other band entirely. At most one popup is raised per poll, most
     * urgent first, so a swarm notice cannot bury a perimeter breach.
     */
    private fun pollRemoteId(tracks: List<Track> = emptyList(), matches: List<SigMatch> = emptyList()): RidResult {
        val scanner = ridScanner ?: return RidResult()
        // Beacon elements only refresh when a scan is requested, so the pump
        // has to be driven from here.
        scanner.pumpWifiScan()
        val fix = if (::location.isInitialized) {
            location.last?.let { GeoFix(it.latitude, it.longitude, it.accuracy) }
        } else {
            null
        }
        val now = System.currentTimeMillis()
        val r = scanner.tracker.update(now, fix)

        // One popup, most urgent first. A newly identified aircraft gets the
        // plain "DRONE DETECTED" headline rather than a description of which
        // radio heard it: the operator needs to know what is up there and
        // where, and the provenance belongs in the log.
        val breach = r.perimeterBreaches.firstOrNull()
        val emergency = r.emergencies.firstOrNull()
        val fresh = r.newlyIdentified.firstOrNull()
        var headline: String?
        var detail: String
        when {
            emergency != null -> {
                headline = "DRONE DETECTED · EMERGENCY DECLARED"
                detail = describeContact(emergency, tracks, matches)
            }
            breach != null -> {
                headline = "DRONE DETECTED · INSIDE PERIMETER"
                detail = describeContact(breach, tracks, matches)
            }
            fresh != null -> {
                headline = "DRONE DETECTED"
                detail = describeContact(fresh, tracks, matches)
            }
            r.swarm -> {
                headline = "MULTIPLE DRONES DETECTED"
                detail = "${r.recentlyAppeared} aircraft have begun broadcasting recently."
            }
            else -> {
                headline = null
                detail = ""
            }
        }
        // A drone that announces itself only by network name produces no
        // Remote ID contact, so none of the branches above can see it - which
        // is why the app stayed silent while the phone's own Wi-Fi list showed
        // the aircraft by name. The radio did receive it, so it gets the same
        // popup, announced once per network.
        if (headline == null) {
            val recent = detections.recent(now)
            val behaving = recent.asSequence()
                .mapNotNull { it.event as? DetectionEvent.DroneLikeNetwork }
                .firstOrNull { firstSighting(it.key, now) }
            if (behaving != null) {
                headline = "DRONE DETECTED"
                detail = buildString {
                    append(behaving.finding.headline())
                    val t = behaving.finding.measured
                    if (t != null) {
                        append("\n%.1f MHz · %.1f MHz wide · +%.0f dB".format(
                            Locale.US, t.centerMHz, t.bandwidthMHz, t.excessDb))
                    }
                    append("\n").append(behaving.finding.reasons.joinToString(" · "))
                }
            }
            // Hardware registered to a drone maker. This gets its own wording,
            // NOT "DRONE DETECTED": the same address blocks carry DJI's
            // cameras, gimbals, microphones and headsets, so an address match
            // means their equipment is transmitting, not that it is flying.
            // A decoded DroneID vendor element is different - that one is
            // specific to aircraft - so it keeps the drone wording.
            val hw = recent.asSequence()
                .mapNotNull { it.event as? DetectionEvent.Hardware }
                .firstOrNull { firstSighting(it.key, now) }
            if (headline == null && hw != null) {
                val aircraftSpecific = hw.match.evidence == Evidence.VENDOR_ELEMENT
                headline = if (aircraftSpecific) "DRONE DETECTED" else {
                    "${hw.match.signature.name.uppercase(Locale.US)} HARDWARE DETECTED"
                }
                detail = buildString {
                    append(hw.match.detail)
                    if (!aircraftSpecific) {
                        append("\nRegistered to ").append(hw.match.signature.name)
                        append(". May be an aircraft, a controller or a camera.")
                    }
                    val t = Correlate.trackFor(hw.match.frequencyMHz, hw.match.channelWidthMHz, tracks)
                    if (t != null) {
                        append("\n%.1f MHz · %.1f MHz wide · +%.0f dB".format(
                            Locale.US, t.centerMHz, t.bandwidthMHz, t.excessDb))
                    }
                }
            }
            val named = recent
                .asSequence()
                .mapNotNull { it.event as? DetectionEvent.NamedNetwork }
                .firstOrNull { firstSighting(it.key, now) }
            if (headline == null && named != null) {
                headline = "DRONE DETECTED"
                detail = buildString {
                    append(named.match.label?.takeIf { it.isNotBlank() } ?: named.match.signature.name)
                    append(" · ").append(named.match.signature.name)
                    val t = named.measured
                    if (t != null) {
                        append("\n%.1f MHz · %.1f MHz wide · +%.0f dB".format(
                            Locale.US, t.centerMHz, t.bandwidthMHz, t.excessDb))
                    } else if (named.match.frequencyMHz != null) {
                        append("\n%d MHz".format(Locale.US, named.match.frequencyMHz))
                    }
                }
            }
        }
        // No popup here any more: drones are announced by the threat registry,
        // once each, from confirmed evidence. `headline` and `detail` still
        // mark the event as seen so it is not considered new again.
        @Suppress("UNUSED_VARIABLE") val seen = headline to detail
        return r
    }

    /** The lines a person needs about one Remote ID aircraft. */
    private fun describeContact(
        c: com.drishti.lite.core.rid.RidContact,
        tracks: List<Track> = emptyList(),
        matches: List<SigMatch> = emptyList(),
    ): String = buildString {
        // What it is, as specifically as the broadcast allows.
        c.model?.let { appendLine(it) }
        OpenDroneId.uaTypeName(c.uaType)?.let { appendLine(it) }
        // The sweep's own measurement, where its channel can be tied to a
        // track. This is the honest way to show a Wi-Fi find as a 2.4 GHz
        // detection: the sweep really did measure it.
        val m = matches.firstOrNull { it.label != null && it.label == c.networkName }
        val channel = m?.frequencyMHz
        val width = m?.channelWidthMHz
        val track = Correlate.trackFor(channel, width, tracks)
        if (channel != null || track != null) {
            appendLine(Correlate.measurementLine(track, channel, width))
        }
        c.networkName?.takeIf { it.isNotBlank() }?.let { appendLine("Wi-Fi: $it") }
        append(c.label())
        c.manufacturer?.let { append(" · ").append(it) }
        c.distanceM?.let { append("\n%.0f m away".format(Locale.US, it)) }
        c.bearingDeg?.let { append(" · bearing %.0f°".format(Locale.US, it)) }
        c.heightAboveTakeoffM?.let { append("\n%.0f m above take-off".format(Locale.US, it)) }
        c.speedMps?.let { append(" · %.0f m/s".format(Locale.US, it)) }
        append("\n")
        if (c.operatorLat != null && c.operatorLon != null) {
            append("Operator: %.5f, %.5f".format(Locale.US, c.operatorLat, c.operatorLon))
            c.operatorDistanceM?.let { append(" (%.0f m)".format(Locale.US, it)) }
        } else {
            append("Operator position not broadcast.")
        }
        if (c.lat != null && c.lon != null) {
            append("\nAircraft: %.5f, %.5f".format(Locale.US, c.lat, c.lon))
        }
    }

    fun stop() {
        stopPolling()
        // Close the summary before the session, so it can be written into the
        // same folder as the raw logs.
        val built = summaryBuilder?.build(
            System.currentTimeMillis(),
            _state.value.activeBand.label,
        )
        summaryBuilder = null
        if (built != null) {
            _state.update { it.copy(summary = built) }
            session?.writeSummary(built.toText(), built.toCsv())
        }
        session?.let {
            it.note(System.currentTimeMillis(), "scan stopped")
            it.close()
        }
        session = null
        NativeBridge.nativeStopRecording(0)
        if (::alerts.isInitialized) { alerts.siren(false, _settings.value); alerts.clearAlertNotification() }
        stopDirectionFinding()
        for (r in radios) NativeBridge.nativeStop(r.dev)
        location.stop()
        runCatching { app.stopService(Intent(app, ScanService::class.java)) }
        _state.update {
            it.copy(
                mode = Mode.IDLE, recording = false, mbPerSec = 0f, sweepsPerSec = 0f, popup = null, sessionName = "",
                sirenOn = false, unacknowledged = 0, silencedUntilMs = 0L,
                threat = Threat.CLEAR, score = 0, tracks = emptyList(), hopChannels = 0,
                message = if (it.mode != Mode.IDLE) "Stopped." else it.message,
            )
        }
    }

    fun calibrate() {
        detectors.values.forEach { it.calibrate() }
        msg("Noise floor re-learned. Do this with no drone nearby.")
    }

    // ----------------------------------------------------------- settings --

    fun updateSettings(transform: (ScanSettings) -> ScanSettings) {
        val old = _settings.value
        val new = transform(old)
        _settings.value = new
        SettingsStore.save(app, new)
        if (_state.value.mode != Mode.LIVE) return
        when {
            new.bandMode != old.bandMode || new.fftsPerBlock != old.fftsPerBlock -> startLive()
            else -> {
                if (new.lnaGain != old.lnaGain || new.vgaGain != old.vgaGain) {
                    vgaNow = new.vgaGain
                    for (r in radios) NativeBridge.nativeSetGains(r.dev, new.lnaGain, vgaNow)
                }
                if (new.biasTee != old.biasTee) {
                    for (r in radios) NativeBridge.nativeSetBiasTee(r.dev, new.biasTee)
                }
            }
        }
    }

    fun ignoreTrack(t: Track) {
        val half = max(0.5, t.bandwidthMHz / 2 + 0.5)
        updateSettings { it.copy(ignored = it.ignored + IgnoreRange(t.centerMHz - half, t.centerMHz + half)) }
        msg("Ignoring %.1f–%.1f MHz".format(Locale.US, t.centerMHz - half, t.centerMHz + half))
    }

    fun clearIgnored() = updateSettings { it.copy(ignored = emptyList()) }

    // ---------------------------------------------------------- recording --

    /**
     * Write the decoded aircraft tracks as KML and GPX.
     *
     * Returns the files written, newest first, or an empty list when nothing
     * with a position was ever decoded - which is the normal outcome of a
     * scan that only saw sweep contacts, since those carry a frequency and a
     * level but no location.
     */
    /**
     * Watch a contact's video channel on the radio that is not covering it.
     *
     * Refuses with one radio. Tuning the only receiver away from sweeping
     * would stop detection for as long as the picture was on screen, which
     * is the wrong trade for a detection system - better to say so than to
     * blind it quietly.
     */
    fun watchVideo(channelMHz: Double): String? {
        if (radios.size < 2) {
            val why = "Video needs a second HackRF - with one, watching would stop detection."
            msg(why)
            return why
        }
        // Use whichever radio is NOT responsible for this channel's band, so
        // the band the aircraft is on keeps being swept.
        val band = if (channelMHz >= 5000) Band.B58 else Band.B24
        val spare = radios.firstOrNull { it.band != band } ?: radios.last()
        val err = videoWatch.start(spare.dev, channelMHz, _settings.value.lnaGain, vgaNow)
        if (err != null) {
            msg(err)
            return err
        }
        msg("Watching %.1f MHz on radio ${spare.dev}. The other radio keeps sweeping.".format(Locale.US, channelMHz))
        return null
    }

    /**
     * Watch a contact's video channel in colour.
     *
     * Colour needs 20 Msps, which is 40 MB/s - the whole of a phone's USB 2
     * port. So the radio decoding it cannot sweep, and a second radio cannot
     * have the bandwidth it needs either: the mono path runs at 8 Msps
     * (16 MB/s) precisely so that it CAN sit alongside a sweep, and colour has
     * no such headroom. Two radios therefore means degraded detection, not
     * unaffected detection, and one radio means none at all.
     *
     * [watchVideo] refuses the one-radio case outright. This allows it, because
     * seeing what the aircraft is looking at is sometimes worth more than the
     * next thirty seconds of sweeping - but it is the operator's call to make
     * knowingly, so both cases are stated plainly before and after. [stopVideo]
     * puts the radio back.
     *
     * Returns a reason string when it will not start, or null on success.
     */
    fun watchVideoColour(
        channelMHz: Double,
        opts: VideoWatch.ColourOpts = VideoWatch.ColourOpts(),
    ): String? {
        if (radios.isEmpty()) {
            val why = "No HackRF connected."
            msg(why)
            return why
        }
        val band = if (channelMHz >= 5000) Band.B58 else Band.B24
        // With two radios, take the one NOT covering this band so the aircraft's
        // own band keeps being swept. With one, there is no choice.
        val pick = radios.firstOrNull { it.band != band } ?: radios.last()
        val err = videoWatch.startColour(pick.dev, channelMHz, _settings.value.lnaGain, vgaNow, opts)
        if (err != null) {
            msg(err)
            return err
        }
        msg(
            if (radios.size >= 2) {
                // Not "the other radio keeps sweeping": at 20 Msps this feed is
                // taking the whole USB port, so the other radio is being
                // starved. It may keep up, badly, or stop completing sweeps
                // altogether - the stall banner reports which.
                val starved = radios.firstOrNull { it.dev != pick.dev }
                ("Colour feed on %.1f MHz, radio ${pick.dev}. DETECTION DEGRADED - " +
                    "the feed takes the whole USB port and is starving " +
                    (starved?.let { "radio ${it.dev} (${it.band.label})" } ?: "the sweep") +
                    ". Close the feed to restore it.")
                    .format(Locale.US, channelMHz)
            } else {
                "Colour feed on %.1f MHz. DETECTION STOPPED - only radio is on video. Close the feed to resume."
                    .format(Locale.US, channelMHz)
            },
        )
        return null
    }

    /**
     * True when a colour feed would stop detection outright rather than merely
     * degrade it, so the UI can warn before it happens.
     *
     * Note that false does NOT mean "no effect": with two radios a 20 Msps feed
     * still starves the other radio's sweep. It only means something is left
     * trying to cover the band.
     */
    val videoPausesDetection: Boolean get() = radios.size < 2

    /** Stop watching and put that radio back on its band. */
    fun stopVideo() {
        // Read before stop(), which clears it.
        val wasDev = videoWatch.busyDev
        val wasOn = videoWatch.state.value.active
        videoWatch.stop()
        if (!wasOn) return
        val s = _settings.value
        // Only the radio that was actually on video. Re-tuning every radio
        // clears bins and the peak-hold history of one that never stopped
        // sweeping, and pushes its next confirming look out by FIRST_DWELL_MS.
        // Peak-hold is what lifts an intermittent hopping contact out of the
        // floor, so throwing it away is a real loss of detection - and it was
        // being paid on every feed close, which is now one tap from any drone
        // alert rather than the rare two-radio action it used to be.
        val back = radios.firstOrNull { it.dev == wasDev }
        if (back != null) tuneRadio(back, s) else for (r in radios) tuneRadio(r, s)
        msg(
            if (radios.size >= 2) "Video stopped - radio $wasDev is sweeping again."
            else "Video stopped - detection resumed.",
        )
    }

    fun exportTracks(): List<File> {
        if (trackExport.isEmpty()) return emptyList()
        val dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "tracks").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date())
        val out = ArrayList<File>(2)
        runCatching {
            File(dir, "drishti-$stamp.kml").also { it.writeText(trackExport.toKml()) }.let { out += it }
        }
        runCatching {
            File(dir, "drishti-$stamp.gpx").also { it.writeText(trackExport.toGpx()) }.let { out += it }
        }
        msg(
            if (out.isEmpty()) {
                "Could not write the track files."
            } else {
                "Exported ${trackExport.trackCount()} track(s), ${trackExport.pointCount()} points."
            },
        )
        return out
    }

    /** Share sheet for a written track file. */
    fun shareFile(f: File, mime: String): Intent? = runCatching {
        val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", f)
        Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "GUARD aircraft tracks")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }.getOrNull()

    fun recordingsDir(): File = File(app.getExternalFilesDir(null) ?: app.filesDir, "recordings").apply { mkdirs() }

    fun toggleRecording() {
        if (_state.value.recording) {
            val bytes = NativeBridge.nativeStopRecording(0)
            _state.update { it.copy(recording = false, message = "Recording saved (%.0f MB).".format(Locale.US, bytes / 1e6)) }
            return
        }
        if (_state.value.mode != Mode.LIVE) { msg("Start live scanning first."); return }
        val s = _settings.value
        val name = "rec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) +
            "_${_state.value.activeBand.sweepMinMHz}-${_state.value.activeBand.sweepMaxMHz}.drs"
        val f = File(recordingsDir(), name)
        val r = NativeBridge.nativeStartRecording(0, f.absolutePath, s.recordSeconds)
        if (r != 0) msg("Recording failed: ${NativeBridge.nativeErrorName(r)}")
        else _state.update { it.copy(recording = true, message = "Recording ${s.recordSeconds} s to ${f.name}") }
    }

    // ------------------------------------------------------------ polling --

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    // ---- confirmed threats --------------------------------------------------
    //
    // The front screen counts only what is in this registry, and only
    // confirmers write to it: a decoded or named Wi-Fi drone, Remote ID, an
    // RC link whose packet period was measured and seen hopping, an analog
    // video carrier with line sync. Ported from the Raspberry Pi DRISHTI
    // project, which detects exactly this way.

    private val threatLock = Any()
    private val threatRegistry = ThreatRegistry()
    private val rcConfirmer = RcConfirmer()
    private val fpvConfirmer = FpvConfirmer()
    private val fpv12Confirmer = FpvConfirmer()
    private val sideHunter = SideBandHunter()
    private var sideSeq = 0L
    private val dwellPlanner = DwellPlanner()
    private val rcAnalysing = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var rcChaseCentre: Double? = null
    private var rcChases = 0
    @Volatile private var lastRcFreq: Double? = null
    private var rcRateHz = RC_RATE_HZ
    private var rcCaptureFails = 0
    private val droneIdHunter = DroneIdHunter()
    private val siren = SirenPolicy()
    private val motion = Motion()
    private val motionLock = Any()

    // ---------------------------------------------------- direction finding
    private class DfTarget(val id: String, val name: String, val freqMHz: Double, val band: Band, val loMHz: Double, val hiMHz: Double)
    private val dfLock = Any()
    @Volatile private var dfTarget: DfTarget? = null
    private val dfFinder = DirectionFinder()
    private val dfMarks = mutableListOf<Triangulation.Mark>()
    private var dfFix: Triangulation.Fix? = null
    private var dfPower: Double? = null
    private var dfLastPublish = 0L
    private var heading: HeadingSensor? = null
    private val didAnalysing = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Decoded OcuSync frames waiting to be put on the map by the receiver loop. */
    private val pendingOcuSync = java.util.concurrent.ConcurrentLinkedQueue<DroneIdHunter.Record>()

    private fun observeThreat(
        key: String,
        role: ThreatRegistry.Role,
        source: ThreatRegistry.Source,
        name: String,
        freqMHz: Double,
        detail: String,
        seenMs: Long,
    ) {
        synchronized(threatLock) { threatRegistry.observe(key, role, source, name, freqMHz, detail, seenMs) }
    }

    /** Advance life cycles, announce new threats once, and publish the list. */
    private fun publishThreats(now: Long) {
        val (events, live) = synchronized(threatLock) { threatRegistry.tick(now) to threatRegistry.live() }
        for (ev in events) {
            if (ev is ThreatRegistry.Event.New) announce(ev.threat, now)
            if (ev is ThreatRegistry.Event.Lost && ev.threat.source == ThreatRegistry.Source.RC_LINK) {
                synchronized(threatLock) { if (ev.threat.key == SUB_RC_KEY) sideHunter.forgetSub() else rcConfirmer.forget() }
            }
        }
        if (live != _state.value.threats) _state.update { it.copy(threats = live) }
        val mo = synchronized(motionLock) {
            motion.retain(live.map { it.key }.toSet())
            live.associate { it.id to motion.info(it.key, now) }
        }
        if (mo != _state.value.motion) _state.update { it.copy(motion = mo) }
        evaluateSiren(live, now)
    }

    /** Sound or stop the siren to match the live threats; publish its state. */
    private fun evaluateSiren(live: List<ThreatRegistry.Threat>, now: Long) {
        val ids = live.map { it.id }
        val s = _settings.value
        val (on, pending, until) = synchronized(threatLock) {
            Triple(siren.shouldSound(ids, now, s.alertSiren && _state.value.mode == Mode.LIVE), siren.unacknowledged(ids).size, siren.silencedUntilMs)
        }
        val untilShown = if (until > now) until else 0L
        if (::alerts.isInitialized) {
            alerts.siren(on, s)
            if (ids.isEmpty()) alerts.clearAlertNotification()
        }
        val st = _state.value
        if (st.sirenOn != on || st.unacknowledged != pending || st.silencedUntilMs != untilShown) {
            _state.update { it.copy(sirenOn = on, unacknowledged = pending, silencedUntilMs = untilShown) }
        }
    }

    /**
     * Start direction finding on a live threat. The operator holds the phone
     * and antenna against the chest and turns slowly through a full circle.
     */
    fun startDirectionFinding(threatId: String) {
        val t = synchronized(threatLock) { threatRegistry.live().firstOrNull { it.id == threatId } } ?: return
        if (t.freqMHz !in 2300.0..6000.0) {
            _state.update { it.copy(message = "Direction finding works on 2.4 and 5.8 GHz signals only.") }
            return
        }
        val band = if (t.freqMHz >= 5000.0) Band.B58 else Band.B24
        val (lo, hi) = when (t.source) {
            // A controller hops over the whole band: track its loudest hops.
            ThreatRegistry.Source.RC_LINK -> 2400.0 to 2483.5
            ThreatRegistry.Source.FPV -> t.freqMHz - 4.0 to t.freqMHz + 4.0
            ThreatRegistry.Source.DRONEID -> t.freqMHz - 5.0 to t.freqMHz + 5.0
            else -> t.freqMHz - 10.0 to t.freqMHz + 10.0
        }
        val h = heading ?: HeadingSensor(app).also { heading = it }
        if (!h.available) {
            _state.update { it.copy(message = "This phone has no rotation sensor, so direction finding is not possible.") }
            return
        }
        location.last?.let { h.setLocation(it.latitude, it.longitude, it.altitude) }
        synchronized(dfLock) {
            if (dfTarget?.id != t.id) { dfMarks.clear(); dfFix = null }
            dfFinder.reset()
            dfPower = null
            dfTarget = DfTarget(t.id, t.name, t.freqMHz, band, lo, hi)
        }
        h.start()
        session?.note(System.currentTimeMillis(), "direction finding started on ${t.id} ${t.name} %.1f MHz".format(Locale.US, t.freqMHz))
        publishDf(System.currentTimeMillis(), force = true)
    }

    fun stopDirectionFinding() {
        heading?.stop()
        synchronized(dfLock) { dfTarget = null }
        _state.update { it.copy(df = null) }
    }

    /** Start a fresh turn (keeps the marked bearings). */
    fun restartTurn() {
        synchronized(dfLock) { dfFinder.reset() }
        publishDf(System.currentTimeMillis(), force = true)
    }

    /** Save the current bearing at the current GPS position. */
    fun markBearing() {
        val loc = location.last
        val now = System.currentTimeMillis()
        val note = synchronized(dfLock) {
            val e = dfFinder.estimate()
            when {
                e == null -> "Finish a full slow turn first."
                loc == null -> "No GPS fix - a bearing needs a position."
                else -> {
                    dfMarks += Triangulation.Mark(loc.latitude, loc.longitude, e.bearingDeg, e.halfWidthDeg, now)
                    dfFix = Triangulation.best(dfMarks)
                    dfFinder.reset()
                    session?.note(now, "DF bearing %s ±%.0f at %.6f,%.6f".format(Locale.US, DirectionFinder.label(e.bearingDeg), e.halfWidthDeg, loc.latitude, loc.longitude))
                    null
                }
            }
        }
        publishDf(now, force = true, noteOverride = note)
    }

    fun clearBearings() {
        synchronized(dfLock) { dfMarks.clear(); dfFix = null }
        publishDf(System.currentTimeMillis(), force = true)
    }

    /** Frequency span whose power stands for a threat's signal. */
    private fun spanOf(t: ThreatRegistry.Threat): Pair<Double, Double> = when (t.source) {
        ThreatRegistry.Source.RC_LINK -> if (t.freqMHz < 2300.0) t.freqMHz - 5.0 to t.freqMHz + 5.0 else 2400.0 to 2483.5
        ThreatRegistry.Source.FPV -> t.freqMHz - 4.0 to t.freqMHz + 4.0
        ThreatRegistry.Source.DRONEID -> t.freqMHz - 5.0 to t.freqMHz + 5.0
        else -> t.freqMHz - 10.0 to t.freqMHz + 10.0
    }

    /** Mean of the three strongest peak-hold bins between lo and hi MHz; null outside the sweep. */
    private fun topPower(radio: Radio, startHz: Double, binHz: Double, loMHz: Double, hiMHz: Double): Double? {
        val n = radio.bins
        if (n <= 0 || binHz <= 0) return null
        val i0 = max(0, ((loMHz * 1e6 - startHz) / binHz - 1).toInt())
        val i1 = min(n - 1, ((hiMHz * 1e6 - startHz) / binHz - 1).toInt())
        if (i1 < i0) return null
        var b1 = -999f; var b2 = -999f; var b3 = -999f
        for (i in i0..i1) {
            val v = radio.peak[i]
            if (v > b1) { b3 = b2; b2 = b1; b1 = v } else if (v > b2) { b3 = b2; b2 = v } else if (v > b3) b3 = v
        }
        return if (b3 > -999f) (b1 + b2 + b3) / 3.0 else b1.toDouble()
    }

    /**
     * Received power of every live threat on this band, gain removed, for the
     * approaching / moving-away verdict.
     */
    private fun feedMotionPower(radio: Radio, band: Band, startHz: Double, binHz: Double, s: ScanSettings) {
        val live = _state.value.threats
        if (live.isEmpty()) return
        val now = System.currentTimeMillis()
        val gain = (s.lnaGain + vgaNow).toDouble()
        for (t in live) {
            if (t.freqMHz <= 0.0 || t.life != ThreatRegistry.Life.ACTIVE) continue
            if ((t.freqMHz >= 5000.0) != (band == Band.B58)) continue
            val (lo, hi) = spanOf(t)
            val p = topPower(radio, startHz, binHz, lo, hi) ?: continue
            synchronized(motionLock) { motion.addPower(t.key, now, p - gain) }
        }
    }

    private fun feedMotionRange(key: String, lat: Double, lon: Double, now: Long) {
        val me = location.last ?: return
        val d = com.drishti.lite.core.rid.Geo.distanceM(me.latitude, me.longitude, lat, lon)
        val b = com.drishti.lite.core.rid.Geo.bearingDeg(me.latitude, me.longitude, lat, lon)
        synchronized(motionLock) { motion.addRange(key, now, d, b) }
    }

    /** Target power this sweep: mean of the three strongest peak-hold bins in its span. */
    private fun dfMeasure(t: DfTarget, radio: Radio, startHz: Double, binHz: Double, now: Long) {
        val n = radio.bins
        if (n <= 0 || binHz <= 0) return
        val i0 = max(0, ((t.loMHz * 1e6 - startHz) / binHz - 1).toInt())
        val i1 = min(n - 1, ((t.hiMHz * 1e6 - startHz) / binHz - 1).toInt())
        if (i1 < i0) return
        var b1 = -999f; var b2 = -999f; var b3 = -999f
        for (i in i0..i1) {
            val v = radio.peak[i]
            if (v > b1) { b3 = b2; b2 = b1; b1 = v } else if (v > b2) { b3 = b2; b2 = v } else if (v > b3) b3 = v
        }
        val pw = if (b3 > -999f) (b1 + b2 + b3) / 3.0 else b1.toDouble()
        val h = heading?.headingDeg ?: Double.NaN
        synchronized(dfLock) {
            dfPower = pw
            if (h.isFinite()) dfFinder.add(h, pw)
        }
        publishDf(now)
    }

    private fun publishDf(now: Long, force: Boolean = false, noteOverride: String? = null) {
        if (!force && now - dfLastPublish < 200) return
        dfLastPublish = now
        val h = heading
        val st = synchronized(dfLock) {
            val t = dfTarget ?: return
            val hd = h?.headingDeg?.takeIf { it.isFinite() }
            val compassOk = (h?.accuracy ?: 0) >= android.hardware.SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM
            val cov = dfFinder.coverage()
            val est = dfFinder.estimate()
            val onBand = _state.value.activeBand == t.band || radios.any { it.band == t.band }
            val note = noteOverride ?: when {
                !onBand -> "Waiting for the ${t.band.label} radio."
                !compassOk -> "Compass needs calibrating: wave the phone in a figure 8, keep the HackRF 20 cm from it."
                est == null && cov < DirectionFinder.MIN_COVERAGE -> "Hold the phone flat against your chest and turn slowly: %d%% of the circle done.".format(Locale.US, (cov * 100).toInt())
                est == null -> "No clear direction: the signal is the same all round. Move to open ground and turn again."
                dfMarks.isEmpty() -> "Bearing found. Tap MARK, walk 50 m or more to the side, then turn again."
                dfFix == null -> "Walk to one side of the first bearing (not towards it) and turn again for a cross-fix."
                else -> "Estimated position on the map (${dfMarks.size} bearings)."
            }
            DfState(
                targetId = t.id, targetName = t.name, freqMHz = t.freqMHz, band = t.band,
                headingDeg = hd, compassOk = compassOk, powerDb = dfPower,
                profile = dfFinder.profile().toList(), coverage = cov, estimate = est,
                marks = dfMarks.toList(), fix = dfFix, note = note,
            )
        }
        _state.update { it.copy(df = st) }
    }

    /** ACKNOWLEDGE: stop the siren for every threat on screen now. */
    fun acknowledge() {
        val now = System.currentTimeMillis()
        val live = synchronized(threatLock) { threatRegistry.live().also { l -> siren.acknowledge(l.map { it.id }) } }
        _state.update { it.copy(popup = null) }
        session?.note(now, "operator acknowledged ${live.size} threat(s)")
        evaluateSiren(live, now)
    }

    /** SILENCE: mute the siren for [SirenPolicy.SILENCE_MS], new threats included. */
    fun silence() {
        val now = System.currentTimeMillis()
        synchronized(threatLock) { siren.silence(now, SirenPolicy.SILENCE_MS) }
        _state.update { it.copy(popup = null) }
        session?.note(now, "operator silenced alarms for 5 min")
        evaluateSiren(synchronized(threatLock) { threatRegistry.live() }, now)
    }

    /** Lift a silence early. */
    fun resumeAlarms() {
        synchronized(threatLock) { siren.resume() }
        val now = System.currentTimeMillis()
        evaluateSiren(synchronized(threatLock) { threatRegistry.live() }, now)
    }

    fun isScanning(): Boolean = _state.value.mode == Mode.LIVE

    private fun announce(t: ThreatRegistry.Threat, now: Long) {
        val title = if (t.role == ThreatRegistry.Role.DRONE) "DRONE DETECTED" else "RC CONTROLLER DETECTED"
        val body = buildString {
            append(t.name)
            if (t.freqMHz > 0) append("\nFrequency %.0f MHz".format(Locale.US, t.freqMHz))
            if (t.detail.isNotBlank()) append("\n").append(t.detail)
            location.last?.let { append("\nYour position %.5f, %.5f".format(Locale.US, it.latitude, it.longitude)) }
        }
        _state.update { st -> st.copy(popup = AlertPopup(Threat.ALERT, title, body, now, t.id, t)) }
        if (::alerts.isInitialized) alerts.fire(Threat.ALERT, "$title: ${t.name}", _settings.value)
        session?.note(now, "$title ${t.id} ${t.name} ${"%.1f".format(Locale.US, t.freqMHz)} MHz ${t.detail}")
    }

    private suspend fun maybeDwell(radio: Radio, s: ScanSettings) {
        if (_state.value.mode != Mode.LIVE) return
        if (videoWatch.busyDev == radio.dev) return
        // Direction finding needs every sweep: no confirming looks meanwhile.
        if (dfTarget != null) return
        if (SystemClock.elapsedRealtime() < radio.nextDwellAt) return
        val b58 = radio.band != Band.B24
        val now = System.currentTimeMillis()
        // A capture must not be taken while the last one is still being
        // analysed: taking it waits on the analysis, and that would stall
        // the sweep. Video looks do not capture, so they may always go.
        val analysing = rcAnalysing.get() || didAnalysing.get()
        // A half-confirmed video carrier is finished before any other look.
        if (!b58) radio.fpvChase = null
        if (radio.fpvChase != null) {
            fpvDwell(radio, s)
            return
        }
        val seq = radio.dwellSeq++
        // A promising RC look being chased goes first; DroneID waits a turn.
        val did = !analysing && (b58 || rcChaseCentre == null) && synchronized(threatLock) { droneIdHunter.wantsLook(b58, seq, now) }
        val sideOn = s.scanSubGhz || s.scan12Ghz
        val sideEvery = if (sideHunter.subStickyActive) 2L else SIDE_EVERY
        val side = !analysing && sideOn && seq % sideEvery == sideEvery - 1
        val digital = if (b58 && s.digitalFpv && seq % 2L == 0L) {
            synchronized(threatLock) { sideHunter.digitalCandidate(radio.lastTracks, ridScanner?.apChannels58 ?: emptyList(), now) }
        } else null
        when {
            side -> sideLook(radio, s)
            did -> droneIdDwell(radio, s, b58)
            !b58 -> if (!analysing) rcDwell(radio, s)
            digital != null && !analysing -> digitalDwell(radio, s, digital)
            else -> fpvDwell(radio, s)
        }
    }

    /** Take one IQ capture and wait for it; false if the USB did not deliver. */
    private suspend fun captureNow(radio: Radio, s: ScanSettings, freqMHz: Double, rate: Int, samples: Int, waitMs: Long): Boolean {
        val r = NativeBridge.nativeStartCapture(radio.dev, (freqMHz * 1e6).toLong(), rate, samples, s.lnaGain, vgaNow)
        if (r != 0) return false
        val deadline = SystemClock.elapsedRealtime() + waitMs
        while (SystemClock.elapsedRealtime() < deadline && NativeBridge.nativeCaptureFilled(radio.dev) < samples) delay(5)
        return NativeBridge.nativeTakeCapture(radio.dev)
    }

    private fun wideLook(radio: Radio): SideBandHunter.WideLook? {
        val o = DoubleArray(7)
        if (NativeBridge.nativeAnalyseWideband(radio.dev, SideBandHunter.CAPTURE_RATE_HZ.toDouble(), o) < 7) return null
        return SideBandHunter.WideLook(o[0], o[1], o[2], o[3], o[4], o[5].toInt(), o[6])
    }

    /** Is this wide 5.8 GHz carrier on all the time (video) or framed (Wi-Fi)? */
    private suspend fun digitalDwell(radio: Radio, s: ScanSettings, freqMHz: Double) {
        val got = captureNow(radio, s, freqMHz, SideBandHunter.CAPTURE_RATE_HZ, SideBandHunter.WIDE_SAMPLES, 200L)
        val look = if (got) wideLook(radio) else null
        tuneRadio(radio, s)
        radio.nextDwellAt = SystemClock.elapsedRealtime() + DWELL_GAP_MS
        val tNow = System.currentTimeMillis()
        if (look == null) {
            _state.update { it.copy(dwellNote = "Digital video look %.0f MHz: capture incomplete".format(Locale.US, freqMHz)) }
            return
        }
        val c = synchronized(threatLock) { sideHunter.observeDigital(freqMHz, look, tNow) }
        if (c != null) {
            observeThreat("dfpv:" + (c.freqMHz / 10).roundToInt(), ThreatRegistry.Role.DRONE, ThreatRegistry.Source.DIGITAL_VIDEO,
                c.label, c.freqMHz, c.detail, tNow)
        }
        _state.update {
            it.copy(dwellNote = "Digital video look %.0f MHz: %s (on %.0f%%)".format(
                Locale.US, freqMHz, if (look.videoLike) "steady, video-like" else "framed, Wi-Fi-like", look.duty * 100))
        }
        publishThreats(tNow)
    }

    /** A short look outside the swept bands: 1.2/1.3 GHz video, or sub-GHz RC. */
    private suspend fun sideLook(radio: Radio, s: ScanSettings) {
        val n = sideSeq++
        val sub = when {
            !s.scan12Ghz -> true
            !s.scanSubGhz -> false
            sideHunter.subStickyActive -> n % 3L != 2L
            else -> n % 2L == 0L
        }
        if (sub) subGhzLook(radio, s) else look12(radio, s)
    }

    private suspend fun subGhzLook(radio: Radio, s: ScanSettings) {
        val now = System.currentTimeMillis()
        val centre = synchronized(threatLock) { sideHunter.nextSubCentre(now) }
        val rate = rcRateHz
        val samples = (rate * RC_DWELL_S).toInt()
        val got = captureNow(radio, s, centre, rate, samples, (RC_DWELL_S * 1000).toLong() + 600L)
        tuneRadio(radio, s)
        radio.nextDwellAt = SystemClock.elapsedRealtime() + DWELL_GAP_MS
        if (!got) {
            _state.update { it.copy(dwellNote = "Sub-GHz look %.0f MHz: capture incomplete".format(Locale.US, centre)) }
            return
        }
        rcAnalysing.set(true)
        scope.launch(Dispatchers.Default) {
            try {
                val f = NativeBridge.RC_FIELDS
                val out = DoubleArray(f * RC_MAX_EMITTERS)
                val k = NativeBridge.nativeAnalyseCapture(radio.dev, out, RC_MAX_EMITTERS)
                val em = (0 until k).map {
                    SideBandHunter.Narrow(out[it * f], out[it * f + 1], out[it * f + 2], out[it * f + 3], out[it * f + 11] > 0.5)
                }
                val tNow = System.currentTimeMillis()
                val c = synchronized(threatLock) { sideHunter.observeSub(centre, em, tNow) }
                if (c != null) observeThreat(SUB_RC_KEY, ThreatRegistry.Role.RC, ThreatRegistry.Source.RC_LINK, c.label, c.freqMHz, c.detail, tNow)
                val timed = em.count { it.rcTiming }
                _state.update {
                    it.copy(dwellNote = "Sub-GHz look %.0f MHz: %d signals, %d timed%s".format(
                        Locale.US, centre, em.size, timed, if (c != null) ", RC confirmed" else ""))
                }
                publishThreats(tNow)
            } finally {
                rcAnalysing.set(false)
            }
        }
    }

    private suspend fun look12(radio: Radio, s: ScanSettings) {
        val now = System.currentTimeMillis()
        val centres = synchronized(threatLock) { sideHunter.next12Centres(now) }
        var hit: Double? = null
        for (c in centres) {
            if (!captureNow(radio, s, c, SideBandHunter.CAPTURE_RATE_HZ, SideBandHunter.WIDE_SAMPLES, 200L)) continue
            val look = wideLook(radio) ?: continue
            if (sideHunter.is12Candidate(look)) { hit = c + look.peakOffsetMHz; break }
        }
        var locked = false
        if (hit != null) {
            synchronized(threatLock) { sideHunter.stick12(centres.first { kotlin.math.abs(it - hit) <= 12.0 }, now) }
            val (lk, lineUs) = videoLock(radio, s, hit)
            locked = lk
            val tNow = System.currentTimeMillis()
            val carrier = synchronized(threatLock) { fpv12Confirmer.observe(hit, lk, lineUs, tNow) }
            if (carrier != null) {
                observeThreat("fpv12:" + carrier.firstMs, ThreatRegistry.Role.DRONE, ThreatRegistry.Source.FPV, "Analog FPV video 1.2 GHz",
                    carrier.freqMHz, (if (carrier.lineUs < 63.8) "NTSC" else "PAL") + " video line sync locked", tNow)
            }
        }
        tuneRadio(radio, s)
        radio.nextDwellAt = SystemClock.elapsedRealtime() + DWELL_GAP_MS
        _state.update {
            it.copy(dwellNote = "1.2 GHz look %s: %s".format(Locale.US, centres.joinToString("/") { "%.0f".format(Locale.US, it) },
                when { hit == null -> "nothing"; locked -> "video sync locked"; else -> "carrier, no sync" }))
        }
        publishThreats(System.currentTimeMillis())
    }

    /** Try for analog video line sync at freq; returns (locked, line µs). */
    private suspend fun videoLock(radio: Radio, s: ScanSettings, freqMHz: Double): Pair<Boolean, Double> {
        if (NativeBridge.nativeStartVideo(radio.dev, (freqMHz * 1e6).toLong(), FPV_RATE_HZ, s.lnaGain, vgaNow) != 0) return false to 0.0
        val stats = LongArray(3)
        var locks = 0
        var lineUs = 0.0
        val end = SystemClock.elapsedRealtime() + FPV_LOOK_MS
        while (SystemClock.elapsedRealtime() < end) {
            delay(50)
            NativeBridge.nativeVideoStats(radio.dev, stats)
            val lu = stats[2] / 1000.0
            if (stats[1] == 1L && FpvConfirmer.isVideoLine(lu)) { lineUs = lu; if (++locks >= 2) break }
        }
        return (locks >= 2) to lineUs
    }

    /**
     * Park on one published DroneID centre for 515 ms at 15.36 Msps, go back
     * to sweeping, and matched-filter + decode in the background.
     */
    private suspend fun droneIdDwell(radio: Radio, s: ScanSettings, b58: Boolean) {
        val now = System.currentTimeMillis()
        val centre = synchronized(threatLock) { droneIdHunter.nextCentre(b58, now) }
        val samples = DroneIdHunter.CAPTURE_SAMPLES
        val r = NativeBridge.nativeStartCapture(radio.dev, (centre * 1e6).toLong(), DroneIdHunter.SAMPLE_RATE_HZ, samples, s.lnaGain, vgaNow)
        if (r != 0) {
            tuneRadio(radio, s)
            radio.nextDwellAt = SystemClock.elapsedRealtime() + DWELL_GAP_MS
            _state.update { it.copy(dwellNote = "DJI look failed to tune: ${NativeBridge.nativeErrorName(r)}") }
            return
        }
        val deadline = SystemClock.elapsedRealtime() + DID_DEADLINE_MS
        while (SystemClock.elapsedRealtime() < deadline && NativeBridge.nativeCaptureFilled(radio.dev) < samples) delay(10)
        val got = NativeBridge.nativeTakeCapture(radio.dev)
        tuneRadio(radio, s)
        radio.nextDwellAt = SystemClock.elapsedRealtime() + DWELL_GAP_MS
        if (!got) {
            _state.update { it.copy(dwellNote = "DJI look %.1f MHz: capture incomplete (USB below 15.36 Msps)".format(Locale.US, centre)) }
            return
        }
        didAnalysing.set(true)
        scope.launch(Dispatchers.Default) {
            try {
                val records = NativeBridge.nativeAnalyseDroneId(radio.dev, DroneIdHunter.MAX_BURSTS).mapNotNull { DroneIdHunter.parse(it) }
                val tNow = System.currentTimeMillis()
                val outcomes = synchronized(threatLock) { droneIdHunter.onLook(centre, records, tNow) }
                for (o in outcomes) when (o) {
                    is DroneIdHunter.Outcome.Decoded -> {
                        val rec = o.record
                        synchronized(threatLock) { threatRegistry.drop(DID_BEACON_KEY, tNow) }
                        observeThreat(
                            "did:" + rec.serial, ThreatRegistry.Role.DRONE, ThreatRegistry.Source.DRONEID,
                            rec.modelLabel, o.centreMHz, droneIdDetail(rec), tNow,
                        )
                        if (pendingOcuSync.size < 32) pendingOcuSync.add(rec)
                        if (rec.hasPosition) {
                            feedMotionRange("did:" + rec.serial, rec.lat, rec.lon, tNow)
                            synchronized(motionLock) { motion.addFix("did:" + rec.serial, tNow, rec.lat, rec.lon) }
                        }
                        session?.note(tNow, "DJI DroneID decoded %s serial %s at %.1f MHz pos %.6f,%.6f pilot %.6f,%.6f".format(
                            Locale.US, rec.modelLabel, rec.serial, o.centreMHz, rec.lat, rec.lon, rec.pilotLat, rec.pilotLon))
                    }
                    is DroneIdHunter.Outcome.Beacon -> observeThreat(
                        DID_BEACON_KEY, ThreatRegistry.Role.DRONE, ThreatRegistry.Source.DRONEID, "DJI drone (OcuSync)",
                        o.centreMHz, "DroneID beacon seen ${o.hits}× · telemetry not readable (encrypted or weak)", tNow,
                    )
                }
                val best = records.firstOrNull()
                val what = when {
                    best == null -> "no beacon"
                    best.decoded -> "decoded ${best.modelLabel}"
                    best.pair -> "beacon found, not decodable (sym1 %.0f%%)".format(Locale.US, best.pilotMatch * 100)
                    else -> "weak match %.0f×".format(Locale.US, best.peakRatio)
                }
                _state.update { it.copy(dwellNote = "DJI look %.1f MHz: %s".format(Locale.US, centre, what)) }
                publishThreats(tNow)
            } finally {
                didAnalysing.set(false)
            }
        }
    }

    private fun ocuSyncMessages(r: DroneIdHunter.Record): List<com.drishti.lite.core.rid.RidMessage> {
        val m = ArrayList<com.drishti.lite.core.rid.RidMessage>(4)
        m += com.drishti.lite.core.rid.RidMessage.BasicId(OpenDroneId.ID_TYPE_SERIAL, 2, r.serial)
        if (r.hasPosition) m += com.drishti.lite.core.rid.RidMessage.Location(
            r.lat, r.lon, null, null, r.heightM.toDouble(), null, null, null, 2, null,
        )
        m += com.drishti.lite.core.rid.RidMessage.Vendor("DJI", r.productType.takeIf { it >= 0 }, DroneIdHunter.modelName(r.productType), null, null)
        // OcuSync DroneID carries the pilot's live app GPS (type 1).
        if (r.hasPilot) m += com.drishti.lite.core.rid.RidMessage.System(r.pilotLat, r.pilotLon, null, 1)
        return m
    }

    /** "serial 1581F… · 230 m NE · height 87 m · pilot 40 m SW" */
    private fun droneIdDetail(r: DroneIdHunter.Record): String {
        val me = location.last
        val parts = mutableListOf("OcuSync DroneID decoded", "serial ${r.serial}")
        fun rel(lat: Double, lon: Double): String? = me?.let {
            val d = com.drishti.lite.core.rid.Geo.distanceM(it.latitude, it.longitude, lat, lon)
            val b = com.drishti.lite.core.rid.Geo.bearingDeg(it.latitude, it.longitude, lat, lon)
            "%.0f m %s".format(Locale.US, d, com.drishti.lite.core.rid.Geo.compass(b))
        }
        if (r.hasPosition) parts += rel(r.lat, r.lon) ?: "at %.5f, %.5f".format(Locale.US, r.lat, r.lon)
        else parts += "no GPS fix broadcast"
        parts += "height ${r.heightM} m"
        if (r.hasPilot) parts += "pilot " + (rel(r.pilotLat, r.pilotLon) ?: "%.5f, %.5f".format(Locale.US, r.pilotLat, r.pilotLon))
        if (r.hasHome) parts += "took off " + (rel(r.homeLat, r.homeLon) ?: "%.5f, %.5f".format(Locale.US, r.homeLat, r.homeLon))
        return parts.joinToString(" · ")
    }

    /**
     * Park on a 20 MHz window of 2.4 GHz for 150 ms of raw IQ, go straight
     * back to sweeping, and time the packets in the background.
     */
    private suspend fun rcDwell(radio: Radio, s: ScanSettings) {
        val now = System.currentTimeMillis()
        // Aim where a controller is: the confirmed link's frequency, or else
        // where the sweep is seeing wide hopping right now. Aiming does not
        // change what counts as confirmation - only where the next look goes.
        val sweepHop = AlarmLevel.strongRc(radio.lastTracks.filter { it.confirmed })?.centerMHz
            ?: radio.lastTracks.firstOrNull { it.id == Detector.RC_TRACK_ID && it.score >= 55 }?.centerMHz
        val active = (if (synchronized(threatLock) { rcConfirmer.isConfirmed(now) }) lastRcFreq else null) ?: sweepHop
        val centre = dwellPlanner.nextRcCentre(active, rcChaseCentre)
        val chased = rcChaseCentre != null
        rcChaseCentre = null
        val rate = rcRateHz
        val samples = (rate * RC_DWELL_S).toInt()
        val r = NativeBridge.nativeStartCapture(radio.dev, (centre * 1e6).toLong(), rate, samples, s.lnaGain, vgaNow)
        if (r != 0) {
            tuneRadio(radio, s)
            radio.nextDwellAt = SystemClock.elapsedRealtime() + DWELL_GAP_MS
            _state.update { it.copy(dwellNote = "RC look failed to tune: ${NativeBridge.nativeErrorName(r)}") }
            return
        }
        val deadline = SystemClock.elapsedRealtime() + (RC_DWELL_S * 1000).toLong() + 600L
        while (SystemClock.elapsedRealtime() < deadline && NativeBridge.nativeCaptureFilled(radio.dev) < samples) delay(10)
        val got = NativeBridge.nativeTakeCapture(radio.dev)
        tuneRadio(radio, s)
        radio.nextDwellAt = SystemClock.elapsedRealtime() + DWELL_GAP_MS
        if (!got) {
            // USB could not keep up. Two misses in a row: halve the rate
            // (a 10 MHz window), which a phone port carries more easily.
            if (++rcCaptureFails >= 2 && rcRateHz > RC_RATE_FALLBACK_HZ) rcRateHz = RC_RATE_FALLBACK_HZ
            _state.update { it.copy(dwellNote = "RC look %.0f MHz: capture incomplete".format(Locale.US, centre)) }
            return
        }
        rcCaptureFails = 0
        rcAnalysing.set(true)
        scope.launch(Dispatchers.Default) {
            try {
                val f = NativeBridge.RC_FIELDS
                val out = DoubleArray(f * RC_MAX_EMITTERS)
                val n = NativeBridge.nativeAnalyseCapture(radio.dev, out, RC_MAX_EMITTERS)
                val emitters = (0 until n).filter { out[it * f + 11] > 0.5 }.map {
                    RcConfirmer.Emitter(out[it * f], out[it * f + 3], out[it * f + 2], out[it * f + 1])
                }
                val tNow = System.currentTimeMillis()
                val (report, why, promising) = synchronized(threatLock) {
                    val rep = rcConfirmer.observe(emitters, tNow, centre)
                    Triple(rep, rcConfirmer.lastReject, rcConfirmer.lastDwellPromising)
                }
                if (report != null) {
                    lastRcFreq = report.freqMHz
                    observeThreat(
                        "rc", ThreatRegistry.Role.RC, ThreatRegistry.Source.RC_LINK, report.protocol, report.freqMHz,
                        "2.4 GHz · hopping over %.0f MHz · packet every %.1f ms".format(Locale.US, report.hopSpreadMHz, report.priMs),
                        tNow,
                    )
                    rcChases = 0
                } else if (promising && rcChases < RC_CHASE_DWELLS) {
                    rcChases++
                    rcChaseCentre = centre
                    radio.nextDwellAt = SystemClock.elapsedRealtime() + CHASE_GAP_MS
                } else if (!chased) {
                    rcChases = 0
                }
                _state.update {
                    it.copy(dwellNote = "RC look %.0f MHz: %d timed, %s".format(Locale.US, centre, emitters.size, if (report != null) "confirmed" else why))
                }
                publishThreats(tNow)
            } finally {
                rcAnalysing.set(false)
            }
        }
    }

    /** Point at one nominated 5.8 GHz carrier and test it for video line sync. */
    private suspend fun fpvDwell(radio: Radio, s: ScanSettings) {
        val now = System.currentTimeMillis()
        val pinned = synchronized(threatLock) { fpvConfirmer.pinned() }
        val chase = radio.fpvChase
        radio.fpvChase = null
        val f = chase ?: dwellPlanner.fpvCandidates(radio.lastTracks, pinned, now).firstOrNull()
        if (f == null) {
            radio.nextDwellAt = SystemClock.elapsedRealtime() + DWELL_GAP_MS
            return
        }
        val r = NativeBridge.nativeStartVideo(radio.dev, (f * 1e6).toLong(), FPV_RATE_HZ, s.lnaGain, vgaNow)
        if (r != 0) {
            tuneRadio(radio, s)
            radio.nextDwellAt = SystemClock.elapsedRealtime() + DWELL_GAP_MS
            return
        }
        val stats = LongArray(3)
        var locks = 0
        var lineUs = 0.0
        val end = SystemClock.elapsedRealtime() + FPV_LOOK_MS
        while (SystemClock.elapsedRealtime() < end) {
            delay(50)
            NativeBridge.nativeVideoStats(radio.dev, stats)
            val lu = stats[2] / 1000.0
            if (stats[1] == 1L && FpvConfirmer.isVideoLine(lu)) {
                lineUs = lu
                if (++locks >= 2) break
            }
        }
        tuneRadio(radio, s)
        radio.nextDwellAt = SystemClock.elapsedRealtime() + DWELL_GAP_MS
        val locked = locks >= 2
        val tNow = System.currentTimeMillis()
        val carrier = synchronized(threatLock) { fpvConfirmer.observe(f, locked, lineUs, tNow) }
        if (!locked) { dwellPlanner.fpvMiss(f, tNow); synchronized(threatLock) { sideHunter.noteAnalogMiss(f, tNow) } }
        // First lock, not yet confirmed: take the second look now rather than
        // after other looks or a band switch. The confirmation rule is unchanged.
        if (locked && carrier == null && chase == null) {
            radio.fpvChase = f
            radio.nextDwellAt = SystemClock.elapsedRealtime() + FPV_CHASE_GAP_MS
            bandSwitchAtMs = maxOf(bandSwitchAtMs, SystemClock.elapsedRealtime() + FPV_CHASE_HOLD_MS)
        }
        if (carrier != null) {
            observeThreat(
                "fpv:" + carrier.firstMs, ThreatRegistry.Role.DRONE, ThreatRegistry.Source.FPV, "Analog FPV video",
                carrier.freqMHz,
                (if (carrier.lineUs < 63.8) "NTSC" else "PAL") + " video line sync locked",
                tNow,
            )
        }
        _state.update {
            it.copy(dwellNote = "Video look %.0f MHz: %s".format(Locale.US, f, if (locked) "line sync locked" else "no video"))
        }
        publishThreats(tNow)
    }

    private fun startPolling() {
        stopPolling()
        pollJob = scope.launch {
            var bins = 0
            var avg = FloatArray(0)
            var peak = FloatArray(0)
            val stats = LongArray(8)
            var lastStatT = SystemClock.elapsedRealtime()
            var lastBytes = 0L
            var lastSweeps = 0L
            var stalledSince = 0L
            var deadSince = 0L
            var lastRecoverAt = 0L
            var recoverTries = 0
            val lastLogMs = HashMap<Int, Long>()
            var lastThreat = Threat.CLEAR
            var lostCount = 0

            while (isActive) {
                delay(50)
                val s = _settings.value
                val now = System.currentTimeMillis()

                // Every radio, every tick. One loop rather than one coroutine
                // each: the work per radio is a few hundred microseconds, and
                // keeping them in step means the two bands are measured at the
                // same instant - which is what makes an RC link on 2.4 and a
                // video downlink on 5.8 provably the same aircraft rather than
                // two sightings eight seconds apart.
                val results = ArrayList<DetectorResult>(radios.size)
                for (radio in radios) {
                    pumpRadio(radio, s, now)?.let { results += it }
                }
                // NOT a `continue`. The stats block below is what notices a
                // radio that has stopped delivering, so skipping it on an
                // empty tick would disable stall detection at precisely the
                // moment it matters.
                if (results.isNotEmpty()) {
                Health.frameProduced(now)
                val res = mergeResults(results)
                handleResult(res, s, now, lastLogMs, lastThreat)
                lastThreat = res.threat
                // FAST PATH, every frame: only what the waterfall, the
                // spectrum and the threat banner read. Deliberately free of
                // list building and string formatting, because this runs
                // twenty times a second and the waterfall's smoothness
                // depends on it. tracks is deliberately absent: it is a fresh
                // list of fresh objects every frame, so including it made the
                // state unequal to its predecessor every time and recomposed
                // every panel on screen. The snapshot below refreshes it.
                _state.update {
                    it.copy(
                        threat = res.threat, score = res.score,
                        hopChannels = res.hopChannels,
                    )
                }
                // SLOW PATH, a few times a second: everything else.
                maybeSnapshot(res)
                }

                // CONFIRMING LOOKS. Every few seconds a radio leaves the sweep
                // briefly: 2.4 GHz to time RC packets, 5.8 GHz to test a
                // carrier for video line sync. Here, in this loop, so a look
                // can never race the sweep it interrupts.
                for (radio in radios) maybeDwell(radio, s)

                val t = SystemClock.elapsedRealtime()
                if (t - lastStatT >= 500) {
                    val dt = (t - lastStatT) / 1000f
                    lastStatT = t
                    // Each radio is measured on its own, so one dying while
                    // the other keeps sweeping is visible rather than hidden
                    // in a combined figure.
                    var mbps = 0f
                    var sps = 0f
                    // The same two figures over the radios that are SUPPOSED to
                    // be sweeping, i.e. excluding one that is decoding video.
                    // A fixed-tune radio completes no sweeps by design while
                    // pushing 40 MB/s, so leaving it in the totals both hides a
                    // real stall on the other radio and invents one of its own.
                    var sweepMbps = 0f
                    var sweepSps = 0f
                    var sweepingRadios = 0
                    val onVideoDev = videoWatch.busyDev
                    for (radio in radios) {
                        NativeBridge.nativeGetStats(radio.dev, radio.stats)
                        radio.mbPerSec =
                            (radio.stats[0] - radio.lastBytes).coerceAtLeast(0) / 1e6f / dt
                        radio.sweepsPerSec =
                            (radio.stats[1] - radio.lastSweeps).coerceAtLeast(0) / dt
                        radio.lastBytes = radio.stats[0]
                        radio.lastSweeps = radio.stats[1]
                        mbps += radio.mbPerSec
                        sps += radio.sweepsPerSec
                        if (radio.dev != onVideoDev) {
                            sweepMbps += radio.mbPerSec
                            sweepSps += radio.sweepsPerSec
                            sweepingRadios++
                        }
                        recoverRadio(radio, t)
                    }
                    stats[6] = if (radios.isEmpty()) 0L else radios[0].stats[6]
                    val sweeps24 = radios.firstOrNull { it.band == Band.B24 }?.sweepsPerSec ?: 0f
                    val sweeps58 = radios.firstOrNull { it.band == Band.B58 }?.sweepsPerSec ?: 0f
                    val mode = _state.value.mode
                    val sl = session
                    _state.update {
                        it.copy(
                            // Rounded to what the screen actually prints.
                            // Unrounded, the noise in the last decimal emitted
                            // a new state - and so a recomposition - on every
                            // pass of this loop, for a number that never
                            // looked any different.
                            // Scanning, but nothing coming back. THIS is what
                            // the operator has been calling "hanging": the
                            // screen holds its last frame because the radio
                            // stopped delivering, and nothing on it said so.
                            // Judged on the sweeping radios alone. When the
                            // only radio is on video there is nothing left to
                            // stall, so sweepingRadios is 0 and the warning is
                            // correctly silent; when a second radio is meant to
                            // be covering the band, its stall is reported even
                            // though a picture is up - which is exactly the case
                            // a single global video flag used to hide.
                            radioStalled = if (mode != Mode.IDLE && sweepingRadios > 0 &&
                                sweepSps <= 0f
                            ) {
                                if (stalledSince == 0L) stalledSince = t
                                if (t - stalledSince > 3_000L) {
                                    // The USB rate is the discriminator, so it
                                    // is printed rather than described. Bytes
                                    // still arriving means the link is alive
                                    // and sweeps are failing to COMPLETE;
                                    // zero means the radio has gone quiet.
                                    if (onVideoDev >= 0 && videoWatch.state.value.colourMode) {
                                        // A colour feed is 20 Msps, 40 MB/s, which
                                        // is the whole of a USB 2 port. The sweep
                                        // stopping while it is up is the expected
                                        // consequence, not a hardware fault, so it
                                        // names the cause it can actually act on.
                                        // A mono feed leaves room, so a stall
                                        // alongside one is a real fault and falls
                                        // through to the USB-power messages below.
                                        "Sweep stopped while the colour feed is open. The feed " +
                                            "takes 40 MB/s, which is the whole USB port, so the " +
                                            "other radio is being starved. Close the feed to get " +
                                            "detection back."
                                    } else if (sweepMbps > 0.05f) {
                                        "USB alive at %.1f MB/s but no sweep is completing. "
                                            .format(Locale.US, sweepMbps) +
                                            "Blocks are being dropped before a band pass finishes - " +
                                            "usually marginal USB power. Try a powered OTG hub."
                                    } else {
                                        "No data from the radio at all (0.0 MB/s). The HackRF is " +
                                            "still connected but has stopped sending. A HackRF " +
                                            "powered from the phone alone browns out under load - " +
                                            "use a powered OTG hub, then Stop and Start."
                                    }
                                } else {
                                    null
                                }
                            } else {
                                stalledSince = 0L
                                null
                            },
                            mbPerSec = kotlin.math.round(mbps * 10f) / 10f,
                            sweepsPerSec24 = kotlin.math.round(sweeps24),
                            sweepsPerSec58 = kotlin.math.round(sweeps58),
                            sweepsPerSec = kotlin.math.round(sps),
                            badBlocks = stats[3],
                            recording = stats[7] == 1L, recordedMb = stats[4] / 1e6f,
                            sessionMb = (sl?.bytesWritten ?: 0L) / 1e6f,
                            sessionRows = sl?.rowsWritten ?: 0L,
                        )
                    }
                    // A radio that stops streaming without a detach event is
                    // handled per radio in recoverRadio(), called above.
                    // AUTO: alternate bands so one receiver covers both.
                    if (mode == Mode.LIVE) {
                        val sNow = _settings.value
                        val dfBand = dfTarget?.band
                        if (sNow.bandMode == BandMode.AUTO && dfBand != null) {
                            // Hold the band the DF target is on.
                            if (_state.value.activeBand != dfBand && tune(dfBand, sNow)) {
                                _state.update { it.copy(activeBand = dfBand, tracks = emptyList(), threat = Threat.CLEAR, score = 0) }
                            }
                            bandSwitchAtMs = t + sNow.autoDwellSeconds * 1000L
                            if (_state.value.bandSecondsLeft != 0) _state.update { it.copy(bandSecondsLeft = 0) }
                        } else if (sNow.bandMode == BandMode.AUTO) {
                            val leftMs = bandSwitchAtMs - t
                            if (leftMs <= 0) {
                                val next = if (_state.value.activeBand == Band.B24) Band.B58 else Band.B24
                                session?.note(System.currentTimeMillis(), "band switch -> ${next.label}")
                                if (tune(next, sNow)) {
                                    _state.update { it.copy(activeBand = next, tracks = emptyList(), threat = Threat.CLEAR, score = 0) }
                                }
                            } else {
                                val left = ((leftMs + 999) / 1000).toInt()
                                if (left != _state.value.bandSecondsLeft) _state.update { it.copy(bandSecondsLeft = left) }
                            }
                        } else if (_state.value.bandSecondsLeft != 0) {
                            _state.update { it.copy(bandSecondsLeft = 0) }
                        }
                    }

                    if (mode == Mode.REPLAY && stats[6] == 0L) {
                        withContext(Dispatchers.Main) { stop(); msg("Replay finished.") }
                    }
                }
            }
        }
    }


    /**
     * Restart one radio that has gone silent.
     *
     * The device stays enumerated throughout - LINK reads ONLINE and no
     * detach broadcast arrives - so it has not been unplugged. What happened
     * is in libhackrf: a single USB transfer completing with any status other
     * than LIBUSB_TRANSFER_COMPLETED sets device->streaming = false and stops
     * resubmitting, reporting nothing to anyone. A HackRF drawing ~400 mA
     * produces exactly that kind of glitch on a marginal supply.
     *
     * Nothing upstream can prevent it, but the stream can be started again:
     * nativeStartSweep is hackrf_stop_rx then init_sweep and start_rx_sweep,
     * the same call that began it. Per radio, so one recovering does not
     * disturb the other.
     */
    private fun recoverRadio(radio: Radio, nowElapsed: Long) {
        if (_state.value.mode == Mode.IDLE) {
            radio.deadSince = 0L
            radio.recoverTries = 0
            return
        }
        // The radio decoding video is never restarted: tuneRadio would put it
        // back on the sweep and the picture would die under the operator. It
        // survives today only incidentally, because both video branches in
        // handleTransfer still count their bytes, so mbPerSec looks healthy.
        if (radio.dev == videoWatch.busyDev) {
            radio.deadSince = 0L
            radio.recoverTries = 0
            return
        }
        // A COLOUR feed takes 40 MB/s, the whole USB port, so the OTHER radio
        // is starved by design. Restarting it cannot give bandwidth back; all
        // that does is clear bins and the peak-hold history - which is what
        // catches frequency-hopping contacts - and push the next confirming
        // look out by FIRST_DWELL_MS, four times over, before declaring
        // hardware failure that is not there. The stall banner reports the
        // starvation instead, and closing the feed re-arms recovery.
        //
        // A MONOCHROME feed is 8 Msps, 16 MB/s, chosen precisely so a sweep
        // fits beside it. A silent radio there is a real fault, so recovery
        // runs as normal - which is the whole point of the mono option.
        if (videoWatch.busyDev >= 0 && videoWatch.state.value.colourMode) {
            radio.deadSince = 0L
            radio.recoverTries = 0
            return
        }
        if (radio.mbPerSec > 0.001f) {
            radio.deadSince = 0L
            radio.recoverTries = 0
            return
        }
        if (radio.deadSince == 0L) radio.deadSince = nowElapsed
        if (nowElapsed - radio.deadSince <= 3_000L) return
        if (nowElapsed - radio.lastRecoverAt <= 4_000L) return
        radio.lastRecoverAt = nowElapsed
        radio.recoverTries++
        if (radio.recoverTries <= MAX_RECOVER_TRIES) {
            msg("Radio ${radio.dev} (${radio.band.label}) silent - restarting (${radio.recoverTries}/$MAX_RECOVER_TRIES)")
            if (tuneRadio(radio, _settings.value)) radio.deadSince = nowElapsed
        } else {
            msg(
                "Radio ${radio.dev} (${radio.band.label}) stopped after $MAX_RECOVER_TRIES restarts. " +
                    "It is still connected but sending nothing - almost always USB power.",
            )
            radio.recoverTries = 0
            radio.deadSince = 0L
        }
    }

    /**
     * Read one radio, detect on its band, and publish its waterfall frame.
     *
     * Returns that radio's result, or null when it had nothing new. Each
     * radio keeps its own buffers because the two bands differ in width, and
     * its own detector instance because the channel grids and thresholds are
     * band-specific.
     */
    private fun pumpRadio(radio: Radio, s: ScanSettings, now: Long): DetectorResult? {
        val n = NativeBridge.nativeBinCount(radio.dev)
        if (n != radio.bins) {
            radio.bins = n
            radio.avg = FloatArray(n)
            radio.peak = FloatArray(n)
        }
        if (n <= 0) return null
        if (NativeBridge.nativeGetSpectrum(radio.dev, radio.avg, radio.peak) <= 0) return null

        val band = radio.band
        val startHz = NativeBridge.nativeStartHz(radio.dev)
        val binHz = NativeBridge.nativeBinHz(radio.dev)
        // crop to the band's display range (bin i is at startHz + (i+1)*binHz)
        val lo = max(0, ceil((band.displayMinHz - startHz) / binHz - 1).toInt())
        val hi = min(n - 1, floor((band.displayMaxHz - startHz) / binHz - 1).toInt())
        if (hi <= lo) return null

        val a = radio.avg.copyOfRange(lo, hi + 1)
        val p = radio.peak.copyOfRange(lo, hi + 1)
        val firstHz = NativeBridge.binFrequencyHz(startHz, binHz, lo)
        val tDet = System.nanoTime()
        val res = detector(band).process(a, p, firstHz, binHz, s, now)
        radio.lastTracks = res.allTracks
        dfTarget?.let { if (it.band == band) dfMeasure(it, radio, startHz, binHz, now) }
        feedMotionPower(radio, band, startHz, binHz, s)
        // Keep a CONFIRMED controller held while the sweep keeps seeing it hop
        // across 14+ channels. This never creates an RC threat - only the
        // packet-timing confirmer can - it only stops one that is plainly
        // still on from being dropped between confirming looks.
        if (band == Band.B24 && AlarmLevel.strongRc(res.tracks) != null) {
            synchronized(threatLock) { threatRegistry.refresh("rc", System.currentTimeMillis()) }
        }
        // Auto-gain from the 2.4 GHz radio only. Run from both, the two would
        // fight over one shared gain setting every second.
        if (s.autoGain && radio.dev == 0) autoGain(p, now)

        val frame = SpectrumFrame(
            firstHz, firstHz + (a.size - 1) * binHz,
            reduceMax(a, DISPLAY_POINTS), reduceMax(p, DISPLAY_POINTS),
            reduceMin(res.floorDb, DISPLAY_POINTS),
            s.thresholdDb, res.refDb, res.threat, band,
        )
        // Per-band, for the spectrum pane that asks for one band...
        frameFlow(band).value = frame
        // ...and the combined stream the waterfall filters for itself.
        _frames.value = frame
        session?.let { sl ->
            val loc = location.last
            sl.frame(
                now, band, res.threat, res.score, res.hopChannels, res.allTracks.size,
                res.refDb, radio.sweepsPerSec, s.lnaGain, vgaNow,
            )
            for (tr in res.allTracks) {
                sl.event(now, band, tr, res.threat, res.hopChannels, loc?.latitude, loc?.longitude)
            }
            sl.spectrum(now, band, firstHz, binHz, p, a, res.floorDb)
        }
        Health.detector((System.nanoTime() - tDet) / 1000)
        return res
    }

    /**
     * Fold every radio's result into one view of the air.
     *
     * The whole point of the second radio: downstream sees a single track
     * list spanning both bands, so AlarmLevel can find an RC link on 2.4 GHz
     * sitting beside a video downlink on 5.8 and treat the pair as one
     * aircraft. With a single radio alternating bands, that pairing was
     * almost impossible to witness.
     */
    private fun mergeResults(results: List<DetectorResult>): DetectorResult {
        if (results.size == 1) return results[0]
        val worst = results.maxBy { it.threat.ordinal }
        return worst.copy(
            tracks = results.flatMap { it.tracks },
            allTracks = results.flatMap { it.allTracks },
            newlyConfirmed = results.flatMap { it.newlyConfirmed },
            hopChannels = results.sumOf { it.hopChannels },
            hopScore = results.maxOf { it.hopScore },
            score = results.maxOf { it.score },
            threat = worst.threat,
        )
    }

    /** Housekeeping for a tick in which no radio produced a frame. */
    private fun maybeFinishTick() = Unit

    /**
     * The band a signal is IN, from its own frequency. The log used to record
     * the band on screen at the moment of writing, so in AUTO a 5.8 GHz signal
     * logged just after a switch was filed as "2.4 GHz" (seen in the field
     * log of 15 Dec: 5732 MHz rows labelled 2.4 GHz and 2434 MHz rows labelled
     * 5.8 GHz).
     */
    private fun roundTo(deg: Double): Double = kotlin.math.round(deg * 1e5) / 1e5

    private fun bandOf(centerMHz: Double): Band = if (centerMHz >= 4000.0) Band.B58 else Band.B24

    private fun handleResult(res: DetectorResult, s: ScanSettings, now: Long, lastLogMs: HashMap<Int, Long>, lastThreat: Threat) {
        val live = _state.value.mode == Mode.LIVE

        // Log only signals worth reviewing later. Logging every confirmed track
        // once produced 7,300 rows in 20 minutes of field use, almost all of it
        // noise, which made the log useless.
        val toLog = (res.newlyConfirmed + res.tracks).filter { t ->
            if (t.score < LOG_MIN_SCORE) return@filter false
            val last = lastLogMs[t.id]
            last == null || now - last > RELOG_MS
        }
        for (t in toLog.distinctBy { it.id }) {
            lastLogMs[t.id] = now
            val loc = location.last
            log.add(
                LogEntry(
                    now, bandOf(t.centerMHz).label + if (live) "" else " (replay)", t.centerMHz, t.bandwidthMHz, t.peakDb, t.excessDb,
                    t.cls.short, t.score, loc?.latitude, loc?.longitude, loc?.accuracy, s.lnaGain, s.vgaGain,
                    t.steadinessDb, t.burstiness, t.presence,
                ),
            )
        }
        if (lastLogMs.size > 500) lastLogMs.clear()

        val top = res.tracks.firstOrNull()
        val text = when {
            top != null && top.score >= res.hopScore ->
                "%.1f MHz, %.0f MHz wide, +%.0f dB — %s".format(Locale.US, top.centerMHz, top.bandwidthMHz, top.excessDb, top.cls.label)
            res.hopChannels > 0 -> "Frequency hopping on ${res.hopChannels} channels — possible control link (or Bluetooth)"
            else -> "Signal above threshold"
        }

        val raised = res.threat.ordinal > lastThreat.ordinal
        // "Serious" has to mean an aircraft, not a busy band, or the phone
        // buzzes in a pocket all day and the one that matters is ignored.
        val flying = AlarmLevel.alarming(res.tracks).isNotEmpty()
        val serious = flying && res.threat.ordinal >= Threat.WARNING.ordinal
        // Alert when the level rises, and keep reminding while it stays up, so
        // a drone that appears while the phone is in a pocket is not missed.
        // The sweep never raises an alarm (the Pi project's rule:
        // test_sweep_never_mints_threat). It nominates; confirmers decide.
        if (serious && (raised || now - lastAlertMs > REPEAT_ALERT_MS)) {
            lastAlertMs = now
        }
        if (!serious) lastAlertMs = 0L

        // An on-screen popup for anything newly confirmed that matters: the
        // drone's video link and the pilot's RC controller both qualify.
        // Aircraft and controllers only. This popup used to fire for anything
        // newly confirmed above the score threshold, including Wi-Fi-like and
        // bursty traffic, which landed as a bare "SIGNAL DETECTED" the moment
        // the app opened in any building. The banner was gated in 1.3.0 and
        // this was missed - same fault, same rule, now applied in both places.
        // One rule for banner, popup and notification. A track only counts if
        // AlarmLevel.alarming() admits it given everything else on the air, so
        // an RC-like hopper with no drone beside it stays quiet.
        // No sweep popups. See above.

        if (live && (res.threat != lastThreat || now - lastOngoingMs > 5_000)) {
            lastOngoingMs = now
            alerts.updateOngoing(
                _state.value.threats.let { th ->
                    val d = th.count { it.role == ThreatRegistry.Role.DRONE }
                    val r = th.count { it.role == ThreatRegistry.Role.RC }
                    if (d + r == 0) "No threats detected" else "$d drone, $r RC detected"
                },
                ScanService.stopPendingIntent(app),
            )
        }
    }

    /** Dismisses the on-screen detection dialog. */
    fun dismissPopup() {
        _state.update { it.copy(popup = null) }
    }

    /** Fires a sample alert so the user can confirm sound and vibration work. */
    fun testAlert() {
        alerts.test(_settings.value)
        msg("Test alert sent. No sound? Check the phone is not on silent, and that notifications are allowed for GUARD.")
    }

    /**
     * Keeps the strongest signal in a usable window without user input.
     * A nearby access point reached -20 dBm in field logs, and hand-set gains
     * of 40/46 saturated the entire band into one 83 MHz "signal". Moves one
     * 2 dB step at a time, at most once a second.
     */
    private fun autoGain(peak: FloatArray, nowMs: Long) {
        if (nowMs - lastAgcMs < 1000) return
        var top = -200f
        for (v in peak) if (v > top) top = v
        val target = when {
            top > OVERLOAD_DBM -> vgaNow - 4
            top > HIGH_DBM -> vgaNow - 2
            top < LOW_DBM -> vgaNow + 2
            else -> vgaNow
        }.coerceIn(VGA_MIN, VGA_MAX)
        if (target == vgaNow) return
        lastAgcMs = nowMs
        vgaNow = target
        // Off the frame loop. nativeSetGains performs two USB control
        // transfers, and running it here made frame production wait for them.
        val lna = _settings.value.lnaGain
        scope.launch(Dispatchers.IO) {
            for (r in radios) runCatching { NativeBridge.nativeSetGains(r.dev, lna, target) }
        }
        Log.i(TAG, "auto gain: strongest ${"%.0f".format(top)} dBm -> VGA $vgaNow dB")
    }

    private fun msg(text: String) {
        _state.update { it.copy(message = text) }
    }

    private fun reduceMax(src: FloatArray, points: Int): FloatArray {
        if (src.size <= points) return src
        return FloatArray(points) { i ->
            val a = i * src.size / points
            val b = max(a + 1, (i + 1) * src.size / points)
            var m = src[a]
            for (k in a + 1 until b) if (src[k] > m) m = src[k]
            m
        }
    }

    private fun reduceMin(src: FloatArray, points: Int): FloatArray {
        if (src.size <= points) return src.copyOf()
        return FloatArray(points) { i ->
            val a = i * src.size / points
            val b = max(a + 1, (i + 1) * src.size / points)
            var m = src[a]
            for (k in a + 1 until b) if (src[k] < m) m = src[k]
            m
        }
    }
}
