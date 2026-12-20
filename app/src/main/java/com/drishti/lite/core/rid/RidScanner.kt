package com.drishti.lite.core.rid

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.IntentFilter
import android.location.LocationManager
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.drishti.lite.core.sig.BleObservation
import com.drishti.lite.core.sig.ApBehaviour
import com.drishti.lite.core.sig.DroneSsids
import com.drishti.lite.core.sig.SigMatch
import com.drishti.lite.core.sig.SignatureMatcher
import com.drishti.lite.core.sig.WifiObservation

/**
 * Receives Remote ID using the phone's own Bluetooth and Wi-Fi radios.
 *
 * The HackRF is not involved. This runs beside the sweep and needs no hardware
 * beyond the handset, which is the whole appeal: a compliant aircraft hands over
 * its serial, its position and its operator's position for free, over radios the
 * phone already has.
 *
 * Both transports are optional and each degrades on its own:
 *
 *  - Bluetooth LE works from Android 8. Remote ID is often sent as a BT5
 *    extended advertisement, so legacy-only scanning misses it; scanning is
 *    unfiltered and sorted in code, because service-data filters are applied
 *    inconsistently across chipsets and silently drop aircraft on some phones.
 *  - Wi-Fi needs Android 11 for access to a beacon's information elements.
 *    Below that the Wi-Fi half is simply unavailable. Scans are also throttled
 *    by the system, so results are taken as the platform refreshes them rather
 *    than by asking repeatedly.
 *
 * [available] says whether anything is actually being received, so a verdict is
 * never drawn from a radio that was never listening.
 */
class RidScanner(
    private val context: Context,
    settings: RidSettings = RidSettings(),
) {
    val tracker = RidTracker(settings)

    /** True while at least one transport is running. */
    @Volatile
    var available: Boolean = false
        private set

    /** Why Remote ID is not being received, for the UI to explain itself. */
    @Volatile
    var unavailableReason: String? = "not started"
        private set

    private var bleScanner: BluetoothLeScanner? = null
    private var bleRunning = false
    private var wifiRunning = false
    private var wifiCallback: Any? = null

    /**
     * Drone hardware recognised at the Wi-Fi or Bluetooth layer but not
     * broadcasting a decodable identity - a DJI access point with a hidden
     * name, say, or an ExpressLRS transmitter in configuration mode. Keyed by
     * radio address, newest reading wins, stale entries dropped on read.
     */
    private val matches = LinkedHashMap<String, Pair<SigMatch, Long>>()

    /**
     * Name-independent access-point analysis. Catches a drone whose network
     * is renamed, hidden, or built on a generic Wi-Fi module that no vendor
     * table lists.
     */
    val behaviour = ApBehaviour()

    /** Counters for the diagnostic line, so a silent receiver is visible. */
    /**
     * A drone network found by its name alone.
     *
     * No catalog, no sweep corroboration, no scoring: if the network name
     * contains one of the words below, it is reported. This is the direct
     * path the operator asked for, and it exists because every cleverer route
     * built on top of it had a way of staying silent - the catalog matched
     * only names that START with "DJI", the behavioural path needed the sweep
     * to agree on the same channel, and both ran inside the sweep loop.
     */
    data class DroneNetwork(
        val bssid: String,
        val ssid: String,
        val frequencyMHz: Int,
        val rssi: Int,
        val seenMs: Long,
        /** The pattern that matched, so the alert can show its reason. */
        val matchedOn: String,
    )

    private val keywordHits = LinkedHashMap<String, DroneNetwork>()

    /**
     * Networks whose name carries a drone maker's word, still on the air.
     *
     * A substring match, deliberately. "DJI Avata", "Mini3Pro_DJI" and
     * "dji-fpv" all match; so would a network a person happened to name after
     * the city of Djibouti. In the environment this is used in, that trade is
     * the right way round - a missed aircraft costs more than a rare odd name,
     * and the name is shown so the operator can judge it in a second.
     */
    fun namedDroneNetworks(nowMs: Long = System.currentTimeMillis()): List<DroneNetwork> {
        synchronized(keywordHits) {
            keywordHits.entries.removeAll { nowMs - it.value.seenMs > NETWORK_STALE_MS }
            return keywordHits.values.sortedByDescending { it.rssi }
        }
    }

    private var scanReceiver: BroadcastReceiver? = null
    private var wifiScansRequested = 0
    private var wifiResultsSeen = 0
    private var wifiNetworksLastScan = 0
    private var lastWifiResultMs = 0L

    /**
     * One line saying what the phone's own receivers are actually doing.
     *
     * Without this, "the drone is in my Wi-Fi list but not in the app" cannot
     * be told apart from a missing permission, location services switched off,
     * a throttled scan, or a network the catalog simply does not know. Those
     * four need four different fixes, so the operator needs to see which.
     */
    /**
     * Are Wi-Fi scan results reachable at all?
     *
     * Two conditions, both of which the operator controls and neither of
     * which the app can work around:
     *
     *  - ACCESS_FINE_LOCATION granted, and
     *  - location services switched ON at the system level.
     *
     * Android gates getScanResults() behind both on every current version.
     * NEARBY_WIFI_DEVICES does not substitute for them, whatever its flags.
     * With either missing the list comes back EMPTY while the Wi-Fi screen in
     * settings shows every network - which looks exactly like a broken app
     * and is the first thing to rule out.
     */
    fun wifiBlockedReason(): String? {
        val fine = ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val nearby = Build.VERSION.SDK_INT < 33 || granted(wifiScanPermission())
        if (!fine && !nearby) {
            return "Neither Location nor Nearby devices is granted - no Wi-Fi scanning is possible"
        }
        if (!fine) return "Location permission not granted - Wi-Fi names are hidden from the app"
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val on = runCatching {
            lm?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true ||
                lm?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true
        }.getOrDefault(false)
        if (!on) return "Location is switched OFF - Android returns no Wi-Fi networks to any app until it is on"
        // Permissions fine and location on, but the receiver never started.
        // Previously this combination produced a completely blank screen with
        // nothing to act on.
        if (!wifiRunning) return "Wi-Fi receiver did not start - restart the app, or check Nearby devices permission"
        return null
    }

    fun statusLine(nowMs: Long = System.currentTimeMillis()): String {
        wifiBlockedReason()?.let { return it }
        if (!available) return unavailableReason ?: "receivers unavailable"
        val age = if (lastWifiResultMs == 0L) null else (nowMs - lastWifiResultMs) / 1000
        return buildString {
            append("Wi-Fi: ").append(wifiNetworksLastScan).append(" networks")
            append(" · ").append(wifiResultsSeen).append("/").append(wifiScansRequested).append(" scans")
            if (age != null) append(" · ").append(age).append("s ago") else append(" · no results yet")
            append(" · ").append(behaviour.tracked()).append(" tracked")
            append(" · ").append(matches.size).append(" matched")
        }
    }

    private var lastWifiRequestMs: Long? = null

    /**
     * One background thread for every radio callback.
     *
     * Single-threaded on purpose: the work is cheap but must never run on the
     * UI thread, and one worker keeps the tracker free of further locking.
     * Work is dropped rather than queued without limit, because falling behind
     * on advertisements is harmless and an unbounded queue is not.
     */
    private val worker = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue(64),
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy(),
    )

    /** Addresses already processed recently, so repeats cost nothing. */
    private val seenRecently = LinkedHashMap<String, Long>()

    private fun submit(task: () -> Unit) {
        runCatching { worker.execute(task) }
    }

    /**
     * True when this radio has not been looked at for a while.
     *
     * Most advertisements are the same handful of devices repeating. Remote ID
     * repeats about once a second, so looking at any one address every two
     * seconds loses nothing and removes almost all of the work.
     */
    private fun firstLookIn(address: String, nowMs: Long, everyMs: Long = 2_000): Boolean {
        val last = seenRecently[address]
        if (last != null && nowMs - last < everyMs) return false
        seenRecently[address] = nowMs
        if (seenRecently.size > 512) {
            val it = seenRecently.entries.iterator()
            while (it.hasNext() && seenRecently.size > 384) { it.next(); it.remove() }
        }
        return true
    }

    /** True when Android is rate-limiting Wi-Fi scans. Unknown below API 30. */
    @Volatile
    var wifiScanThrottled: Boolean = true
        private set

    /**
     * Asks for a Wi-Fi scan when enough time has passed.
     *
     * Called from the scan loop. Without this the Wi-Fi half of Remote ID
     * receives whatever stale results happen to be lying around - the parsing
     * works and nothing ever arrives to parse.
     */
    fun pumpWifiScan(nowMs: Long = System.currentTimeMillis()) {
        if (!wifiRunning) return
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return

        // READING IS UNCONDITIONAL. This is the whole fix.
        //
        // getScanResults() returns the system's own current list - the very
        // list the Wi-Fi screen in Android settings is showing. It is there
        // whether or not this app ever asks for a scan, because the OS scans
        // on its own account all the time.
        //
        // Previously this read sat BEHIND the quota gate below, and the only
        // other caller was the results callback. So when the pacer said "not
        // yet" (Android allows four scans per two minutes) and the callback
        // stayed silent - which it does when no scan the app asked for has
        // completed - nothing read the results at all. The data was sitting
        // in the system, the operator could see the drone in their own Wi-Fi
        // list, and this app never once looked at it.
        submit { harvestWifi(wifi) }

        // ASKING for a fresh scan is what the quota governs, and only that.
        // A refusal here costs freshness, never the list itself.
        if (!WifiScanPacer.shouldScan(nowMs, lastWifiRequestMs, wifiScanThrottled)) return
        wifiScansRequested++
        lastWifiRequestMs = nowMs
        wifiScanThrottled = runCatching { wifi.isScanThrottleEnabled }.getOrDefault(true)
        submit { runCatching { wifi.startScan() } }
    }

    /** What to tell the user about Wi-Fi refresh rate, or null if nothing. */
    fun wifiPaceAdvice(): String? =
        if (!wifiRunning) null else WifiScanPacer.advice(wifiScanThrottled)

    /** Signature matches heard inside [MATCH_TIMEOUT_MS], strongest first. */
    fun signatureMatches(nowMs: Long = System.currentTimeMillis()): List<SigMatch> {
        synchronized(matches) {
            matches.entries.removeAll { nowMs - it.value.second > MATCH_TIMEOUT_MS }
            return matches.values
                .sortedWith(compareByDescending<Pair<SigMatch, Long>> { it.first.evidence.rank }
                    .thenByDescending { it.first.rssi })
                .map { it.first }
        }
    }

    private fun record(m: SigMatch, nowMs: Long) {
        synchronized(matches) { matches[m.address] = m to nowMs }
    }

    private val bleCallback = object : ScanCallback() {
        // Both of these arrive on the MAIN thread - the three-argument
        // startScan has no Handler parameter - so they must do nothing but
        // hand the result over and return.
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            submit { handleBle(result) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            val copy = ArrayList(results)
            submit { for (r in copy) handleBle(r) }
        }

        override fun onScanFailed(errorCode: Int) {
            bleRunning = false
            recomputeAvailability("Bluetooth scan failed ($errorCode)")
        }
    }

    /** Starts whichever transports this phone and its permissions allow. */
    fun start() {
        startBle()
        startWifi()
        recomputeAvailability(null)
    }

    fun stop() {
        runCatching { worker.shutdownNow() }
        if (bleRunning) {
            runCatching { bleScanner?.stopScan(bleCallback) }
            bleRunning = false
        }
        if (wifiRunning) {
            stopWifi()
            wifiRunning = false
        }
        available = false
        unavailableReason = "stopped"
    }

    // ------------------------------------------------------------- Bluetooth

    private fun startBle() {
        if (bleRunning) return
        if (!granted(bleScanPermission())) {
            recomputeAvailability("Bluetooth scan permission not granted")
            return
        }
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = mgr?.adapter
        if (adapter == null || !adapter.isEnabled) {
            recomputeAvailability("Bluetooth is off")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            recomputeAvailability("no BLE scanner on this phone")
            return
        }
        // Three settings that together decide whether the phone stays usable.
        //
        // LOW_LATENCY scans at a 100% duty cycle and, with no filter, hands the
        // UI thread every advertisement from every phone, earbud, watch and
        // television in range - thousands a second in a populated place. The
        // framework parcels and parses a ScanRecord for each one before any of
        // our code runs, which is what locks the phone up.
        //
        // BALANCED is ample: Remote ID repeats about once a second. Batching
        // collapses those thousands of callbacks into one per second. Both are
        // requested; if the chipset refuses batching we fall back rather than
        // fail, because some report no batching support at all.
        val builder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setReportDelay(BLE_BATCH_MS)
        if (Build.VERSION.SDK_INT >= 26) {
            // Remote ID is commonly a BT5 extended advertisement. Leaving
            // legacy mode on means never seeing those aircraft at all.
            builder.setLegacy(false).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        }
        // Deliberately no ScanFilter: service-data filters are honoured
        // inconsistently across Bluetooth chipsets, and a filter that silently
        // drops aircraft is worse than sorting the traffic here.
        var ok = runCatching { scanner.startScan(null, builder.build(), bleCallback) }.isSuccess
        if (!ok) {
            // No batching on this chipset. Unbatched, but still BALANCED and
            // still processed off the main thread.
            builder.setReportDelay(0)
            ok = runCatching { scanner.startScan(null, builder.build(), bleCallback) }.isSuccess
        }
        if (ok) {
            bleScanner = scanner
            bleRunning = true
        } else {
            recomputeAvailability("Bluetooth scan could not be started")
        }
    }

    private fun handleBle(result: ScanResult) {
        val record = result.scanRecord ?: return
        val now = System.currentTimeMillis()
        val address = result.device?.address ?: return
        val serviceData = record.serviceData
        val carriesRemoteId = serviceData?.keys?.any { isRemoteIdUuid(it.toString()) } == true
        // An aircraft's own broadcast is always worth reading. Everything else
        // is only worth re-examining occasionally.
        if (!carriesRemoteId && !firstLookIn(address, now)) return

        // Drone hardware often advertises on Bluetooth with its maker's name or
        // company ID while sending no Remote ID at all. That is not a position,
        // but it is worth knowing a drone is powered up nearby.
        SignatureMatcher.match(
            BleObservation(
                address = address,
                name = runCatching { record.deviceName }.getOrNull(),
                companyIds = bleCompanyIds(record),
                rssi = result.rssi,
            ),
        )?.let { record(it, now) }

        val data = serviceData ?: return
        for ((uuid, bytes) in data) {
            if (bytes == null || bytes.isEmpty()) continue
            if (!isRemoteIdUuid(uuid.toString())) continue
            val msgs = OpenDroneId.parseBleServiceData(bytes)
            if (msgs.isNotEmpty()) {
                tracker.onAdvert(address, msgs, RidTransport.BLE, result.rssi, now)
            }
        }
    }

    /**
     * How much spectrum the network occupies, in MHz.
     *
     * This is the figure a person means by the bandwidth of a Wi-Fi drone link,
     * and it is worth having beside the sweep's own measurement: the beacon
     * states what the aircraft intends to occupy, while the sweep measures what
     * it actually does.
     */
    private fun channelWidthMHz(r: android.net.wifi.ScanResult): Int? {
        if (Build.VERSION.SDK_INT < 23) return null
        return when (runCatching { r.channelWidth }.getOrNull()) {
            0 -> 20
            1 -> 40
            2 -> 80
            3 -> 160
            4 -> 80   // 80+80 MHz, two 80 MHz segments
            5 -> 320
            else -> null
        }
    }

    /** Bluetooth SIG company IDs present in an advertisement. */
    private fun bleCompanyIds(record: android.bluetooth.le.ScanRecord): List<Int> =
        runCatching {
            val m = record.manufacturerSpecificData ?: return emptyList()
            val out = ArrayList<Int>(m.size())
            for (i in 0 until m.size()) out += m.keyAt(i)
            out
        }.getOrDefault(emptyList())

    /** Matches 0xFFFA however the platform spells the UUID. */
    private fun isRemoteIdUuid(uuid: String): Boolean {
        val hex = uuid.filter { it.isLetterOrDigit() }.uppercase()
        val short = when {
            hex.length == 4 -> hex
            hex.length >= 8 && hex.startsWith("0000") -> hex.substring(4, 8)
            else -> hex.take(4)
        }
        return short.toIntOrNull(16) == OpenDroneId.BLE_SERVICE_UUID16
    }

    // ------------------------------------------------------------------ Wi-Fi

    private fun startWifi() {
        if (wifiRunning) return
        if (Build.VERSION.SDK_INT < 30) {
            recomputeAvailability(null)
            return
        }
        // EITHER permission is enough to try, and this used to demand the
        // wrong one.
        //
        // On API 33+ wifiScanPermission() returns NEARBY_WIFI_DEVICES, and
        // this refused to start the Wi-Fi path at all without it. But
        // NEARBY_WIFI_DEVICES is not what getScanResults() is gated on -
        // ACCESS_FINE_LOCATION is, on every current Android. NEARBY_WIFI_
        // DEVICES also sits in the "Nearby devices" group with BLUETOOTH_SCAN,
        // so one tap on Deny at that single system prompt killed the entire
        // Wi-Fi path, silently, even with location fully granted.
        //
        // So: start if either is held, and let wifiBlockedReason() explain
        // on screen if results then come back empty.
        val canScan = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
            granted(wifiScanPermission())
        if (!canScan) return
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val cb = object : WifiManager.ScanResultsCallback() {
            // Reading informationElements is a binder call per access point,
            // so with forty networks this would be forty round trips on the
            // UI thread every time a scan completed.
            override fun onScanResultsAvailable() {
                submit { harvestWifi(wifi) }
            }
        }
        val ok = runCatching {
            // BOTH, not either/or. The callback can stay silent when the OS
            // declines a scan, and the broadcast can be missed; each covers
            // the other's gap, and neither is the only way results arrive -
            // see pumpWifiScan(), which reads the cached list on a timer.
            registerScanBroadcast(wifi)
            // Read what the system already has, immediately, before asking
            // for anything. On a phone that has been on for five minutes this
            // alone populates the whole network list.
            submit { harvestWifi(wifi) }
            if (Build.VERSION.SDK_INT >= 30) {
                wifi.registerScanResultsCallback(ContextCompat.getMainExecutor(context), cb)
            }
        }.isSuccess
        if (ok) {
            wifiCallback = cb
            wifiRunning = true
            wifiScanThrottled = runCatching { wifi.isScanThrottleEnabled }.getOrDefault(true)
            pumpWifiScan()
        }
    }

    private fun stopWifi() {
        if (Build.VERSION.SDK_INT < 30) return
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val cb = wifiCallback as? WifiManager.ScanResultsCallback ?: return
        runCatching { if (Build.VERSION.SDK_INT >= 30) wifi.unregisterScanResultsCallback(cb) }
        scanReceiver?.let { r ->
            runCatching { context.applicationContext.unregisterReceiver(r) }
            scanReceiver = null
        }
        wifiCallback = null
    }

    /**
     * Register for scan-result broadcasts.
     *
     * ContextCompat.registerReceiver with RECEIVER_NOT_EXPORTED, not the bare
     * two-argument call: from Android 14 a context-registered receiver for a
     * non-system broadcast MUST declare whether it is exported, and omitting
     * it throws SecurityException. The previous version would have crashed
     * the scanner on any current phone.
     */
    private fun registerScanBroadcast(wifi: WifiManager) {
        if (scanReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                submit { harvestWifi(wifi) }
            }
        }
        val ok = runCatching {
            ContextCompat.registerReceiver(
                context.applicationContext,
                r,
                IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.isSuccess
        if (ok) scanReceiver = r
    }

    /** Centre frequencies (MHz) of 5.6-5.95 GHz access points from the last scan. */
    @Volatile var apChannels58: List<Double> = emptyList()
        private set

    private fun harvestWifi(wifi: WifiManager) {
        val results = runCatching { wifi.scanResults }.getOrNull() ?: return
        val now = System.currentTimeMillis()
        wifiResultsSeen++
        lastWifiResultMs = now
        wifiNetworksLastScan = results.size
        // 5 GHz access points the phone hears well: a wide steady signal on
        // one of these channels is far more likely Wi-Fi than drone video.
        apChannels58 = results.filter { it.frequency in 5600..5950 && it.level >= -80 && DroneSsids.match(it.SSID) == null }
            .map { it.frequency.toDouble() }.distinct()
        for (r in results) {
            val bssid = r.BSSID ?: continue
            // The direct path: does the name carry a maker's word? Checked
            // before anything else, and on every scan result, so nothing
            // downstream can filter it away.
            val ssid = r.SSID
            DroneSsids.match(ssid)?.let { hit ->
                synchronized(keywordHits) {
                    keywordHits[bssid] = DroneNetwork(bssid, ssid!!, r.frequency, r.level, now, hit)
                }
            }
            // Vendor information elements need API 30. The rest of this -
            // the network name, the address block, and everything the
            // behavioural path uses - needs no such thing, and used to be
            // skipped entirely on Android 10 and below because the whole
            // function returned before reading a single scan result.
            val ies = if (Build.VERSION.SDK_INT >= 30) {
                runCatching { r.informationElements }.getOrNull() ?: emptyList()
            } else {
                emptyList()
            }
            val ouis = ArrayList<String>(2)

            for (ie in ies) {
                if (ie.getId() != VENDOR_SPECIFIC_IE) continue
                val buf = runCatching { ie.bytes }.getOrNull() ?: continue
                val body = ByteArray(buf.remaining())
                buf.duplicate().get(body)
                if (body.size < 3) continue
                ouis += "%02X:%02X:%02X".format(
                    body[0].toInt() and 0xFF, body[1].toInt() and 0xFF, body[2].toInt() and 0xFF,
                )

                // A standards Remote ID plate.
                remoteIdPayload(body)?.let { payload ->
                    val msgs = OpenDroneId.parseWifiVendorIe(payload)
                    if (msgs.isNotEmpty()) {
                        tracker.onAdvert(bssid, msgs, RidTransport.WIFI, r.level, now, RidProtocol.ASTM, r.SSID)
                    }
                }

                // DJI's own DroneID. Translated into the standard message
                // shapes so the tracker, the alerts and the UI need no change,
                // and the take-off point lands where the operator is shown.
                if (DjiDroneId.matches(body)) {
                    val frame = DjiDroneId.parse(body)
                    if (!frame.isEmpty) {
                        val msgs = DjiDroneId.toRidMessages(frame)
                        if (msgs.isNotEmpty()) {
                            tracker.onAdvert(bssid, msgs, RidTransport.WIFI, r.level, now, RidProtocol.DJI, r.SSID)
                        }
                    }
                }
            }

            // Whatever the beacon says about its maker, name and address. This
            // is the layer that catches a DJI access point broadcasting no name
            // at all, which every name rule misses.
            val observation = WifiObservation(
                bssid = bssid,
                ssid = r.SSID,
                frequencyMHz = r.frequency,
                rssi = r.level,
                vendorIeOuis = ouis,
                channelWidthMHz = channelWidthMHz(r),
            )
            // Behaviour is recorded for every network, named or not: the
            // whole point of that path is to catch an aircraft no catalog
            // knows, so it cannot be gated on a catalog match.
            behaviour.observe(observation, now)
            SignatureMatcher.match(observation)?.let { record(it, now) }
        }
    }

    /**
     * Strips OUI and type from a vendor IE, if it is a Remote ID one.
     *
     * `getBytes` returns the element body without the id and length, so the
     * OUI is first. Anything that is not FA:0B:BC type 0x0D belongs to some
     * other vendor and is left alone.
     */
    private fun remoteIdPayload(body: ByteArray): ByteArray? {
        if (body.size < 4) return null
        val oui = OpenDroneId.WIFI_OUI
        for (i in oui.indices) if (body[i] != oui[i]) return null
        if (body[3].toInt() and 0xFF != OpenDroneId.WIFI_IE_TYPE) return null
        return body.copyOfRange(4, body.size)
    }

    // ------------------------------------------------------------ permissions

    private fun granted(permission: String?): Boolean {
        if (permission == null) return true
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun recomputeAvailability(reason: String?) {
        available = bleRunning || wifiRunning
        unavailableReason = when {
            available -> null
            reason != null -> reason
            else -> "Remote ID is not being received"
        }
        if (!available) Log.i(TAG, "Remote ID unavailable: $unavailableReason")
    }

    companion object {

        /** Gone from the air this long and the network is no longer current. */
        const val NETWORK_STALE_MS = 60_000L

        private const val TAG = "RidScanner"

        /** Element id 221: vendor-specific information element. */
        private const val VENDOR_SPECIFIC_IE = 221

        /** Drop a signature match not heard again inside this long. */
        private const val MATCH_TIMEOUT_MS = 60_000L

        /** Batch window for Bluetooth results, in ms. */
        private const val BLE_BATCH_MS = 1_000L

        /** Scanning for BLE needs a different permission from Android 12. */
        fun bleScanPermission(): String =
            if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN
            else Manifest.permission.ACCESS_FINE_LOCATION

        /** And Wi-Fi scan results need one from Android 13. */
        fun wifiScanPermission(): String =
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION

        /** Everything the Remote ID watch needs, for the permission request. */
        fun requiredPermissions(): List<String> = buildList {
            add(bleScanPermission())
            add(wifiScanPermission())
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }.distinct()
    }
}
