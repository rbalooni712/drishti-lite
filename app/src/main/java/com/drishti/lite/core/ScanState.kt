package com.drishti.lite.core

import com.drishti.lite.core.rid.FusionState
import com.drishti.lite.core.rid.RidHistory
import com.drishti.lite.core.rid.RidResult

/*
 * The screen's state, kept in a file of its own and free of any Android type.
 *
 * Two reasons. It is read by every panel, so it belongs somewhere obvious
 * rather than buried in the controller; and being Android-free means the
 * equality rule below can be asserted on every push.
 *
 * THE RULE: whatever the sweep's fast path writes here twenty times a second
 * must compare EQUAL to the state before it when nothing the operator can see
 * has changed. StateFlow only emits when the value differs, and Compose only
 * recomposes what reads an emission, so that equality is the single thing
 * standing between a smooth screen and every panel relaying itself out twenty
 * times a second. Putting the track list in the fast path broke it - the list
 * is rebuilt from new objects each frame, so the state never compared equal
 * and the whole screen rebuilt continuously. ScanStateTest holds that line.
 */

enum class Mode { IDLE, LIVE, REPLAY }

/** What the direction-finding panel shows. Lists, not arrays, so it compares by value. */
data class DfState(
    val targetId: String,
    val targetName: String,
    val freqMHz: Double,
    val band: Band,
    val headingDeg: Double?,
    val compassOk: Boolean,
    val powerDb: Double?,
    /** Mean dB per 10° direction, NaN where not yet measured. */
    val profile: List<Double>,
    val coverage: Double,
    val estimate: com.drishti.lite.core.df.DirectionFinder.Estimate?,
    val marks: List<com.drishti.lite.core.df.Triangulation.Mark>,
    val fix: com.drishti.lite.core.df.Triangulation.Fix?,
    val note: String,
)

/** A detection serious enough to interrupt the user with a dialog. */
data class AlertPopup(
    val threat: Threat,
    val headline: String,
    val detail: String,
    val atMs: Long,
    /** The threat this popup announces, for its live direction and movement. */
    val threatId: String? = null,
    /** That threat as announced, so VIEW FEED still has it if it has since gone. */
    val announced: com.drishti.lite.core.confirm.ThreatRegistry.Threat? = null,
)

data class ScanState(
    val mode: Mode = Mode.IDLE,
    val deviceOpen: Boolean = false,
    val deviceInfo: String = "",
    val message: String = "Plug the HackRF into the phone with the USB-C cable, then tap START.",
    val mbPerSec: Float = 0f,
    val sweepsPerSec: Float = 0f,
    val badBlocks: Long = 0,
    val recording: Boolean = false,
    val recordedMb: Float = 0f,
    /** Name of the running session log folder, blank when not scanning. */
    val sessionName: String = "",
    val sessionMb: Float = 0f,
    val sessionRows: Long = 0,
    val threat: Threat = Threat.CLEAR,
    val score: Int = 0,
    val hopChannels: Int = 0,
    val tracks: List<Track> = emptyList(),
    val replayName: String = "",
    /** The band actually being swept right now (differs from the switch in AUTO). */
    val activeBand: Band = Band.B24,
    /** Seconds left before AUTO switches to the other band; 0 when not in AUTO. */
    val bandSecondsLeft: Int = 0,
    /** Set when something worth interrupting for is found; cleared by the user. */
    val popup: AlertPopup? = null,
    /** Aircraft broadcasting Remote ID, heard on the phone's own radios. */
    val rid: RidResult = RidResult(),
    /**
     * Snapshots for the panels, rebuilt a few times a second rather than on
     * every sweep frame.
     *
     * The sweep updates this state twenty times a second because the waterfall
     * and the spectrum need it to. Nothing else does. Filtering and sorting
     * these lists inside composition meant five panels rebuilt twenty times a
     * second and produced fresh list objects each time, so Compose could never
     * skip them. Prepared here, the UI only reads.
     */
    val detectionRows: List<DetectionBus.Entry> = emptyList(),
    val historyRows: List<RidHistory.Record> = emptyList(),
    /** Drone radios found over Wi-Fi or Bluetooth, for the front view. */
    val frontline: List<DetectionBus.Entry> = emptyList(),
    /** What the last finished scan found. Null while one is running. */
    val summary: ScanSummary? = null,
    /** What the phone's own receivers are doing, for the diagnostics line. */
    val receiverStatus: String? = null,
    /** Names of drone networks currently on the air, newest first. */
    val droneNetworks: List<String> = emptyList(),
    /** Set when Android is withholding Wi-Fi results from the app entirely. */
    val wifiBlocked: String? = null,
    /** Set when scanning is on but the radio has delivered nothing lately. */
    val radioStalled: String? = null,
    /** How many HackRFs are open. Two means both bands are live at once. */
    val radioCount: Int = 0,
    /**
     * Confirmed drones and RC controllers, ACTIVE and COASTING. The ONLY
     * threat list the front screen shows and counts. Filled from the
     * ThreatRegistry, which only confirmers can write to.
     */
    val threats: List<com.drishti.lite.core.confirm.ThreatRegistry.Threat> = emptyList(),
    /** What the last confirming look found, e.g. "RC look 2435 MHz: hop spread 2.1/4 MHz". */
    val dwellNote: String? = null,
    /** Direction and approaching / moving away, by threat id. */
    val motion: Map<String, Motion.Info> = emptyMap(),
    /** Direction finding, while it is running; null otherwise. */
    val df: DfState? = null,
    /** The siren is sounding: live threats nobody has acknowledged. */
    val sirenOn: Boolean = false,
    /** Live threats not yet acknowledged. */
    val unacknowledged: Int = 0,
    /** Alarms muted until this wall-clock time; 0 when not silenced. */
    val silencedUntilMs: Long = 0L,
    /** Per-band rates, so a dead radio is visible even while the other runs. */
    val sweepsPerSec24: Float = 0f,
    val sweepsPerSec58: Float = 0f,
    /** What the sweep and Remote ID say when compared. */
    val fusion: FusionState? = null,
    /** The phone's own position, for the centre of the map. Null with no fix. */
    val me: MapPoint? = null,
    val meAccuracyM: Int? = null,
    /** Recent decoded positions per aircraft, keyed as TrackExport keys them. */
    val mapTrails: Map<String, List<MapPoint>> = emptyMap(),
) {
    /**
     * What the headline should say. NOT the raw threat level.
     *
     * The score rises on ordinary 2.4 GHz traffic, so on a phone sitting in
     * any building the banner used to read WATCH or WARNING the moment the
     * app opened, with no drone anywhere. A warning that is always on is not
     * a warning. This reports a level only when something was actually
     * classified as a drone or an RC link, or a radio received a drone by
     * name; everything else reads CLEAR, however busy the band is.
     */
    val alarm: Threat get() = AlarmLevel.of(threat, tracks, frontline.size)
}
