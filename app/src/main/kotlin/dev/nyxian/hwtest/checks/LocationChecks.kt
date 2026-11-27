package dev.nyxian.hwtest.checks

import android.Manifest
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.CancellationSignal
import android.os.SystemClock
import dev.nyxian.hwtest.CheckDef
import dev.nyxian.hwtest.Ctx
import dev.nyxian.hwtest.Mode
import dev.nyxian.hwtest.SkipException
import dev.nyxian.hwtest.check
import dev.nyxian.hwtest.round1
import dev.nyxian.hwtest.waitMs
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.abs

object LocationChecks {

    private const val GNSS_TIMEOUT_MS = 90_000L

    fun all(): List<CheckDef> = listOf(gnss(), network())

    private fun lm(c: Ctx): LocationManager {
        c.needPerm(Manifest.permission.ACCESS_FINE_LOCATION)
        val lm = c.svc<LocationManager>() ?: throw SkipException("no LocationManager")
        if (!lm.isLocationEnabled) throw SkipException("location is off in settings")
        return lm
    }

    private fun constellation(t: Int) = when (t) {
        GnssStatus.CONSTELLATION_GPS -> "gps"; GnssStatus.CONSTELLATION_GLONASS -> "glonass"; GnssStatus.CONSTELLATION_GALILEO -> "galileo"
        GnssStatus.CONSTELLATION_BEIDOU -> "beidou"; GnssStatus.CONSTELLATION_QZSS -> "qzss"; GnssStatus.CONSTELLATION_SBAS -> "sbas"
        GnssStatus.CONSTELLATION_IRNSS -> "navic"; else -> "unknown"
    }

    private fun bandName(hz: Float): String {
        val mhz = hz / 1e6
        val bands = listOf(1575.42 to "L1/E1/B1C", 1561.098 to "B1I", 1602.0 to "G1", 1176.45 to "L5/E5a/B2a", 1207.14 to "E5b/B2I", 1227.6 to "L2", 1278.75 to "E6", 1268.52 to "B3I")
        return bands.minByOrNull { abs(it.first - mhz) }?.takeIf { abs(it.first - mhz) < 8 }?.second ?: "${Math.round(mhz)}MHz"
    }

    private fun gnss() = check("location.gnss", "GNSS fix", Mode.BACKGROUND, GNSS_TIMEOUT_MS + 15_000) { c, s ->
        if (!c.feature("android.hardware.location.gps")) { s.skip("no GNSS feature"); return@check }
        val lm = lm(c)
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) { s.skip("GPS provider disabled"); return@check }
        val sats = s.sub("location.gnss.satellites", "GNSS satellites")
        s.v("hardware", lm.gnssHardwareModelName)
        s.v("year", lm.gnssYearOfHardware)
        val caps = lm.gnssCapabilities
        s.v("caps", mapOf(
            "measurements" to caps.hasMeasurements(), "nav_messages" to caps.hasNavigationMessages(),
            "antenna_info" to caps.hasAntennaInfo(), "msb" to caps.hasMsb(), "msa" to caps.hasMsa(),
            "low_power" to caps.hasLowPowerMode(), "sat_blocklist" to caps.hasSatelliteBlocklist(),
            "measurement_corrections" to caps.hasMeasurementCorrections(), "accumulated_delta_range" to (caps.hasAccumulatedDeltaRange() == 1),
        ))
        val ex = Executors.newSingleThreadExecutor()
        val fix = CountDownLatch(1)
        var ttff = -1
        var maxSeen = 0; var maxUsed = 0; var maxCn0 = 0f
        val perConst = HashMap<String, Int>()
        val bands = HashSet<String>()
        var loc: Location? = null
        val t0 = SystemClock.elapsedRealtime()
        val statusCb = object : GnssStatus.Callback() {
            override fun onFirstFix(ttffMillis: Int) { ttff = ttffMillis }
            override fun onSatelliteStatusChanged(st: GnssStatus) {
                var seen = 0; var used = 0
                val pc = HashMap<String, Int>()
                for (i in 0 until st.satelliteCount) {
                    val cn0 = st.getCn0DbHz(i)
                    if (cn0 > 0) { seen++; pc.merge(constellation(st.getConstellationType(i)), 1, Int::plus) }
                    if (st.usedInFix(i)) used++
                    if (cn0 > maxCn0) maxCn0 = cn0
                    if (st.hasCarrierFrequencyHz(i) && cn0 > 0) bands += bandName(st.getCarrierFrequencyHz(i))
                }
                if (seen > maxSeen) { maxSeen = seen; perConst.clear(); perConst.putAll(pc) }
                if (used > maxUsed) maxUsed = used
            }
        }
        val listener = LocationListener { l -> if (loc == null) { loc = l; fix.countDown() } }
        lm.registerGnssStatusCallback(ex, statusCb)
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, LocationRequest.Builder(1000).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY).build(), ex, listener)
        try {
            fix.waitMs(GNSS_TIMEOUT_MS)
            // Keep listening a little after the fix to see satellites used settle.
            if (loc != null) Thread.sleep(3000)
        } finally {
            lm.removeUpdates(listener)
            lm.unregisterGnssStatusCallback(statusCb)
            ex.shutdown()
        }
        val l = loc
        sats.v("max_seen_with_signal", maxSeen)
        sats.v("max_used_in_fix", maxUsed)
        sats.v("max_cn0_dbhz", round1(maxCn0.toDouble()))
        sats.v("per_constellation", perConst.toSortedMap())
        sats.v("bands", bands.sorted())
        if (maxSeen > 0) sats.pass() else sats.fail("no satellite with signal in ${GNSS_TIMEOUT_MS / 1000}s")
        if (l != null) {
            s.v("ttff_ms", if (ttff > 0) ttff else SystemClock.elapsedRealtime() - t0)
            s.v("accuracy_m", round1(l.accuracy.toDouble()))
            s.v("has_altitude", l.hasAltitude())
            s.v("has_speed", l.hasSpeed())
            s.pass()
        } else {
            s.user("no fix in ${GNSS_TIMEOUT_MS / 1000}s (indoors?) - satellites with signal: $maxSeen")
        }
    }

    private fun network() = check("location.network", "Network location", Mode.BACKGROUND, 40_000) { c, s ->
        val lm = lm(c)
        s.v("providers", lm.allProviders)
        val prov = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.FUSED_PROVIDER).firstOrNull { lm.allProviders.contains(it) && lm.isProviderEnabled(it) && it == LocationManager.NETWORK_PROVIDER }
        if (prov == null) { s.skip("no enabled network location provider"); return@check }
        val props = lm.getProviderProperties(prov)
        s.v("provider", prov)
        s.v("accuracy_class", props?.accuracy)
        val ex = Executors.newSingleThreadExecutor()
        val got = CountDownLatch(1)
        var loc: Location? = null
        val cancel = CancellationSignal()
        val t0 = SystemClock.elapsedRealtime()
        lm.getCurrentLocation(prov, cancel, ex) { l -> loc = l; got.countDown() }
        try {
            if (!got.waitMs(30_000)) { cancel.cancel(); s.fail("no network location in 30 s"); return@check }
        } finally { ex.shutdown() }
        val l = loc
        if (l == null) { s.fail("provider returned no location"); return@check }
        s.v("time_ms", SystemClock.elapsedRealtime() - t0)
        s.v("accuracy_m", round1(l.accuracy.toDouble()))
        s.v("age_s", (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000_000)
        s.pass()
    }
}
