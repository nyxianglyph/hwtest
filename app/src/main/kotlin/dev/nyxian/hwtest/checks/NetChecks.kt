package dev.nyxian.hwtest.checks

import android.Manifest
import android.content.IntentFilter
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.telephony.CellSignalStrengthGsm
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.CellSignalStrengthWcdma
import android.telephony.NetworkRegistrationInfo
import android.telephony.ServiceState
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import android.telephony.euicc.EuiccManager
import dev.nyxian.hwtest.CheckDef
import dev.nyxian.hwtest.Ctx
import dev.nyxian.hwtest.Mode
import dev.nyxian.hwtest.SkipException
import dev.nyxian.hwtest.check
import dev.nyxian.hwtest.round1
import dev.nyxian.hwtest.waitMs
import dev.nyxian.hwtest.withReceiver
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

object NetChecks {

    private const val SPEED_URL = "https://speed.cloudflare.com/__down?bytes=8000000"
    private const val PING_URL = "https://cp.cloudflare.com/generate_204"
    private const val UA = "hwtest/1.0"

    fun all(): List<CheckDef> = listOf(
        wifiState(), wifiLink(), wifiScan(), wifiDns(), wifiHttp(),
        simState(), cellRegistration(), cellSignal(), cellData(), ims(), esim(),
    )

    // ---------------- Wi-Fi ----------------

    private fun wm(c: Ctx) = c.svc<WifiManager>() ?: throw SkipException("no Wi-Fi")

    private fun band(freq: Int) = when (freq) {
        in 2400..2500 -> "2.4GHz"; in 4900..5899 -> "5GHz"; in 5925..7125 -> "6GHz"; in 57000..71000 -> "60GHz"; else -> "other"
    }

    private fun standard(s: Int) = when (s) {
        ScanResult.WIFI_STANDARD_LEGACY -> "legacy"; ScanResult.WIFI_STANDARD_11N -> "11n (Wi-Fi 4)"
        ScanResult.WIFI_STANDARD_11AC -> "11ac (Wi-Fi 5)"; ScanResult.WIFI_STANDARD_11AX -> "11ax (Wi-Fi 6)"
        ScanResult.WIFI_STANDARD_11AD -> "11ad"; ScanResult.WIFI_STANDARD_11BE -> "11be (Wi-Fi 7)"; else -> "unknown($s)"
    }

    private fun wifiNetwork(c: Ctx): Network? {
        val cm = c.svc<ConnectivityManager>()!!
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    private fun wifiState() = check("wifi", "Wi-Fi adapter", Mode.PARALLEL, 10_000) { c, s ->
        if (!c.feature("android.hardware.wifi")) { s.skip("no Wi-Fi feature"); return@check }
        val wm = wm(c)
        s.v("enabled", wm.isWifiEnabled)
        s.v("band_5ghz", wm.is5GHzBandSupported)
        s.v("band_6ghz", wm.is6GHzBandSupported)
        s.v("band_60ghz", wm.is60GHzBandSupported)
        s.v("std_11ax", wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11AX))
        s.v("std_11be", wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11BE))
        s.v("wpa3_sae", wm.isWpa3SaeSupported)
        s.v("sta_ap_concurrency", wm.isStaApConcurrencySupported)
        s.v("sta_concurrency_local_only", wm.isStaConcurrencyForLocalOnlyConnectionsSupported)
        s.v("p2p", wm.isP2pSupported)
        s.v("aware", c.feature("android.hardware.wifi.aware"))
        s.v("rtt", c.feature("android.hardware.wifi.rtt"))
        s.v("passpoint", c.feature("android.hardware.wifi.passpoint"))
        s.v("tdls", wm.isTdlsSupported)
        s.v("max_signal_level", wm.maxSignalLevel)
        if (wm.isWifiEnabled) s.pass() else s.skip("Wi-Fi is off")
    }

    @Suppress("DEPRECATION")
    private fun wifiLink() = check("wifi.link", "Wi-Fi connection", Mode.PARALLEL, 10_000) { c, s ->
        val wm = wm(c)
        if (!wm.isWifiEnabled) { s.skip("Wi-Fi is off"); return@check }
        val cm = c.svc<ConnectivityManager>()!!
        val net = wifiNetwork(c) ?: run { s.user("Wi-Fi on but not connected to a network"); return@check }
        val caps = cm.getNetworkCapabilities(net)
        val wi = (caps?.transportInfo as? WifiInfo)?.takeIf { it.frequency > 0 } ?: wm.connectionInfo
        s.v("frequency_mhz", wi.frequency)
        s.v("band", band(wi.frequency))
        s.v("standard", standard(wi.wifiStandard))
        s.v("link_speed_mbps", wi.linkSpeed)
        s.v("tx_speed_mbps", wi.txLinkSpeedMbps)
        s.v("rx_speed_mbps", wi.rxLinkSpeedMbps)
        s.v("max_tx_mbps", wi.maxSupportedTxLinkSpeedMbps)
        s.v("max_rx_mbps", wi.maxSupportedRxLinkSpeedMbps)
        s.v("rssi_dbm", wi.rssi)
        s.v("signal_level", wm.calculateSignalLevel(wi.rssi))
        s.v("security", wi.currentSecurityType)
        s.v("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        s.v("metered", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false)
        s.v("downstream_kbps", caps?.linkDownstreamBandwidthKbps)
        s.v("upstream_kbps", caps?.linkUpstreamBandwidthKbps)
        val lp = cm.getLinkProperties(net)
        s.v("ipv4", lp?.linkAddresses?.any { it.address is java.net.Inet4Address })
        s.v("ipv6", lp?.linkAddresses?.any { it.address is Inet6Address && !it.address.isLinkLocalAddress })
        s.v("private_dns", lp?.isPrivateDnsActive)
        s.v("mtu", lp?.mtu)
        when {
            wi.rssi <= -127 || wi.frequency <= 0 -> s.fail("link info unreadable (rssi ${wi.rssi}, freq ${wi.frequency})")
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true -> s.fail("connected but not validated (no internet?)")
            else -> s.pass()
        }
    }

    @Suppress("DEPRECATION")
    private fun wifiScan() = check("wifi.scan", "Wi-Fi scan", Mode.SEQUENTIAL, 20_000) { c, s ->
        val wm = wm(c)
        if (!wm.isWifiEnabled) { s.skip("Wi-Fi is off"); return@check }
        c.needPerm(Manifest.permission.ACCESS_FINE_LOCATION)
        if (c.svc<LocationManager>()?.isLocationEnabled != true) { s.skip("location is off (scan results need it)"); return@check }
        val got = CountDownLatch(1)
        var updated = false
        val t0 = SystemClock.elapsedRealtime()
        var started = false
        c.withReceiver(IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), { i ->
            updated = i.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false); got.countDown()
        }) {
            started = wm.startScan()
            if (started) got.waitMs(12_000)
        }
        s.v("scan_started", started)
        s.v("results_fresh", updated)
        if (started && updated) s.v("scan_ms", SystemClock.elapsedRealtime() - t0)
        val res = wm.scanResults
        val bands = res.groupBy { band(it.frequency) }
        s.v("ap_count", res.size)
        s.v("per_band", bands.mapValues { it.value.size }.toSortedMap())
        s.v("best_rssi_per_band", bands.mapValues { e -> e.value.maxOf { it.level } }.toSortedMap())
        s.v("standards_seen", res.groupBy { standard(it.wifiStandard) }.mapValues { it.value.size }.toSortedMap())
        s.v("max_channel_width", res.maxOfOrNull { it.channelWidth }?.let { listOf("20", "40", "80", "160", "80+80", "320").getOrNull(it) })
        when {
            res.isEmpty() -> s.fail("no access points found")
            !started -> s.pass("scan throttled by system; cached results used")
            !updated -> s.pass("scan did not report fresh results; cached results used")
            else -> s.pass()
        }
    }

    private fun wifiDns() = check("wifi.dns", "DNS over Wi-Fi", Mode.SEQUENTIAL, 15_000) { c, s ->
        val net = wifiNetwork(c) ?: throw SkipException("Wi-Fi not connected")
        val hosts = listOf("example.com", "cloudflare.com", "wikipedia.org")
        val out = LinkedHashMap<String, Any?>()
        var ok = 0
        for (h in hosts) {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val a = net.getAllByName(h)
                out[h] = mapOf("ms" to SystemClock.elapsedRealtime() - t0, "v4" to a.count { it is java.net.Inet4Address }, "v6" to a.count { it is Inet6Address })
                ok++
            } catch (t: Throwable) { out[h] = "failed: ${t.javaClass.simpleName}" }
        }
        s.v("lookups", out)
        s.expect(ok == hosts.size, "$ok/${hosts.size} lookups succeeded")
    }

    /** HTTP GET over [net] returning (status, bytes, ttfbMs, totalMs). */
    private fun httpGet(net: Network?, url: String, maxBytes: Long = Long.MAX_VALUE, timeoutMs: Int = 15_000): LongArray {
        val u = URL(url)
        val con = (if (net != null) net.openConnection(u) else u.openConnection()) as HttpURLConnection
        con.connectTimeout = timeoutMs; con.readTimeout = timeoutMs
        con.setRequestProperty("User-Agent", UA)
        con.useCaches = false
        val t0 = SystemClock.elapsedRealtimeNanos()
        try {
            val code = con.responseCode
            val ttfb = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000
            var n = 0L
            val t1 = SystemClock.elapsedRealtimeNanos()
            if (code in 200..299 && code != 204) {
                con.inputStream.use { ins -> val b = ByteArray(65536); while (n < maxBytes) { val r = ins.read(b); if (r < 0) break; n += r } }
            }
            val body = (SystemClock.elapsedRealtimeNanos() - t1) / 1_000_000
            return longArrayOf(code.toLong(), n, ttfb, body)
        } finally { con.disconnect() }
    }

    private fun wifiHttp() = check("wifi.http", "HTTP download over Wi-Fi", Mode.SEQUENTIAL, 40_000) { c, s ->
        val net = wifiNetwork(c) ?: throw SkipException("Wi-Fi not connected")
        val p = httpGet(net, PING_URL)
        s.v("generate_204", mapOf("code" to p[0], "ms" to p[2]))
        val r = httpGet(net, SPEED_URL, 8_000_000, 20_000)
        s.v("http_code", r[0])
        s.v("bytes", r[1])
        s.v("ttfb_ms", r[2])
        val mbps = if (r[3] > 0) r[1] * 8.0 / 1000.0 / r[3] else 0.0
        s.v("download_mbps", round1(mbps))
        s.v("endpoint", "speed.cloudflare.com")
        when {
            p[0] != 204L -> s.fail("connectivity check returned ${p[0]}")
            r[0] != 200L || r[1] < 1_000_000 -> s.fail("download failed: code ${r[0]}, ${r[1]} bytes")
            else -> s.pass()
        }
    }

    // ---------------- Cellular ----------------

    private fun tm(c: Ctx): TelephonyManager {
        if (!c.feature("android.hardware.telephony")) throw SkipException("no telephony")
        return c.svc<TelephonyManager>() ?: throw SkipException("no TelephonyManager")
    }

    private fun simName(st: Int) = when (st) {
        TelephonyManager.SIM_STATE_ABSENT -> "absent"; TelephonyManager.SIM_STATE_READY -> "ready"
        TelephonyManager.SIM_STATE_PIN_REQUIRED -> "pin_required"; TelephonyManager.SIM_STATE_PUK_REQUIRED -> "puk_required"
        TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "network_locked"; TelephonyManager.SIM_STATE_NOT_READY -> "not_ready"
        TelephonyManager.SIM_STATE_PERM_DISABLED -> "perm_disabled"; TelephonyManager.SIM_STATE_CARD_IO_ERROR -> "io_error"
        TelephonyManager.SIM_STATE_CARD_RESTRICTED -> "restricted"; else -> "unknown"
    }

    private fun netType(t: Int) = when (t) {
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"; TelephonyManager.NETWORK_TYPE_NR -> "NR"
        TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"; TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPA+"
        TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"; TelephonyManager.NETWORK_TYPE_HSDPA -> "HSDPA"; TelephonyManager.NETWORK_TYPE_HSUPA -> "HSUPA"
        TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"; TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"; TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"; TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "TD-SCDMA"
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> "unknown"; else -> "type$t"
    }

    private fun activeSubs(c: Ctx): List<SubscriptionInfo> {
        c.needPerm(Manifest.permission.READ_PHONE_STATE)
        val sm = c.svc<SubscriptionManager>() ?: return emptyList()
        return sm.activeSubscriptionInfoList.orEmpty()
    }

    private fun simState() = check("cell.sim", "SIM state", Mode.PARALLEL, 10_000) { c, s ->
        val tm = tm(c)
        s.v("active_modems", tm.activeModemCount)
        s.v("supported_modems", tm.supportedModemCount)
        val states = (0 until tm.activeModemCount).map { simName(tm.getSimState(it)) }
        s.v("slots", states)
        s.v("calls_sms", "not tested (never placed without opt-in)")
        if (c.has(Manifest.permission.READ_PHONE_STATE)) {
            val subs = activeSubs(c)
            s.v("active_subscriptions", subs.size)
            s.v("embedded_subscriptions", subs.count { it.isEmbedded })
            s.v("multisim_config", if (tm.activeModemCount > 1) "dsds" else "single")
        }
        when {
            states.any { it == "io_error" || it == "perm_disabled" } -> s.fail("SIM error: $states")
            states.any { it == "ready" } -> s.pass()
            states.any { it == "pin_required" || it == "puk_required" } -> s.user("SIM locked: unlock it")
            else -> s.user("no SIM detected - insert a SIM to test cellular")
        }
    }

    private fun regName(st: Int) = when (st) {
        ServiceState.STATE_IN_SERVICE -> "in_service"; ServiceState.STATE_OUT_OF_SERVICE -> "out_of_service"
        ServiceState.STATE_EMERGENCY_ONLY -> "emergency_only"; ServiceState.STATE_POWER_OFF -> "power_off"; else -> "unknown$st"
    }

    private fun overrideName(t: Int) = when (t) {
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE -> "none"; TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA -> "LTE_CA"
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO -> "LTE_A_PRO"; TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA -> "NR_NSA"
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED -> "NR_ADVANCED"; else -> "type$t"
    }

    private fun cellRegistration() = check("cell.registration", "Cellular registration", Mode.PARALLEL, 15_000) { c, s ->
        val tm0 = tm(c)
        val subs = activeSubs(c)
        if (subs.isEmpty()) { s.skip("no active subscription"); return@check }
        var anyInService = false
        val problems = ArrayList<String>()
        for (sub in subs.sortedBy { it.simSlotIndex }) {
            val tm = tm0.createForSubscriptionId(sub.subscriptionId)
            val r = s.sub("cell.registration.slot${sub.simSlotIndex}", "Registration SIM slot ${sub.simSlotIndex}")
            r.v("embedded", sub.isEmbedded)
            val ss = tm.serviceState
            val st = ss?.state ?: -1
            r.v("state", regName(st))
            r.v("data_network", netType(tm.dataNetworkType))
            r.v("voice_network", netType(tm.voiceNetworkType))
            r.v("nr_available", ss?.networkRegistrationInfoList?.any { it.accessNetworkTechnology == TelephonyManager.NETWORK_TYPE_NR })
            r.v("registrations", ss?.networkRegistrationInfoList?.map {
                val dom = when (it.domain) { NetworkRegistrationInfo.DOMAIN_CS -> "cs"; NetworkRegistrationInfo.DOMAIN_PS -> "ps"; else -> "cs+ps" }
                val tr = if (it.transportType == 2) "wlan" else "wwan"
                "$dom/$tr:${netType(it.accessNetworkTechnology)}:${if (it.isRegistered) "registered" else if (it.isSearching) "searching" else "not_registered"}"
            })
            r.v("duplex", ss?.duplexMode?.let { listOf("unknown", "fdd", "tdd").getOrNull(it) })
            r.v("bandwidths_khz", ss?.cellBandwidths?.toList())
            // 5G NSA / LTE-CA icon state.
            val latch = CountDownLatch(1)
            var di: TelephonyDisplayInfo? = null
            val ex = Executors.newSingleThreadExecutor()
            val cb = object : TelephonyCallback(), TelephonyCallback.DisplayInfoListener {
                override fun onDisplayInfoChanged(d: TelephonyDisplayInfo) { di = d; latch.countDown() }
            }
            try {
                tm.registerTelephonyCallback(ex, cb)
                latch.waitMs(3_000)
            } catch (_: Throwable) {} finally { try { tm.unregisterTelephonyCallback(cb) } catch (_: Throwable) {}; ex.shutdown() }
            di?.let { r.v("display_network", netType(it.networkType)); r.v("display_override", overrideName(it.overrideNetworkType)) }
            when (st) {
                ServiceState.STATE_IN_SERVICE -> { r.pass(); anyInService = true }
                ServiceState.STATE_POWER_OFF -> r.skip("radio off (airplane mode?)")
                else -> { r.fail("not in service: ${regName(st)}"); problems += "slot${sub.simSlotIndex} ${regName(st)}" }
            }
        }
        if (anyInService && problems.isEmpty()) s.pass() else if (anyInService) s.fail(problems.joinToString()) else if (problems.isEmpty()) s.skip("radio off") else s.fail(problems.joinToString())
    }

    private fun cellSignal() = check("cell.signal", "Cellular signal", Mode.PARALLEL, 10_000) { c, s ->
        val tm0 = tm(c)
        val subs = activeSubs(c)
        if (subs.isEmpty()) { s.skip("no active subscription"); return@check }
        val out = LinkedHashMap<String, Any?>()
        var any = false
        for (sub in subs.sortedBy { it.simSlotIndex }) {
            val ss = tm0.createForSubscriptionId(sub.subscriptionId).signalStrength
            if (ss == null) { out["slot${sub.simSlotIndex}"] = null; continue }
            any = true
            val m = LinkedHashMap<String, Any?>()
            m["level"] = ss.level
            for (cs in ss.cellSignalStrengths) {
                when (cs) {
                    is CellSignalStrengthLte -> m["lte"] = mapOf("rsrp" to cs.rsrp, "rsrq" to cs.rsrq, "rssnr" to cs.rssnr, "level" to cs.level)
                    is CellSignalStrengthNr -> m["nr"] = mapOf("ss_rsrp" to cs.ssRsrp, "ss_rsrq" to cs.ssRsrq, "ss_sinr" to cs.ssSinr, "level" to cs.level)
                    is CellSignalStrengthWcdma -> m["wcdma"] = mapOf("rscp" to cs.dbm, "level" to cs.level)
                    is CellSignalStrengthGsm -> m["gsm"] = mapOf("rssi" to cs.dbm, "level" to cs.level)
                    else -> m[cs.javaClass.simpleName] = cs.dbm
                }
            }
            out["slot${sub.simSlotIndex}"] = m
        }
        s.v("signal", out)
        if (any) s.pass() else s.fail("no signal strength reported")
    }

    private fun cellData() = check("cell.data", "Mobile data", Mode.SEQUENTIAL, 30_000) { c, s ->
        val tm = tm(c)
        val subs = activeSubs(c)
        if (subs.isEmpty()) { s.skip("no active subscription"); return@check }
        val dataSub = SubscriptionManager.getDefaultDataSubscriptionId()
        val dtm = tm.createForSubscriptionId(dataSub)
        s.v("data_enabled", dtm.isDataEnabled)
        s.v("data_state", when (dtm.dataState) { 0 -> "disconnected"; 1 -> "connecting"; 2 -> "connected"; 3 -> "suspended"; 4 -> "disconnecting"; else -> "${dtm.dataState}" })
        s.v("data_slot", subs.firstOrNull { it.subscriptionId == dataSub }?.simSlotIndex)
        if (!dtm.isDataEnabled) { s.skip("mobile data disabled by user"); return@check }
        if (!c.opts.mobileData) { s.skip("mobile data test not opted in"); return@check }
        val cm = c.svc<ConnectivityManager>()!!
        val got = CountDownLatch(1)
        var net: Network? = null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { net = n; got.countDown() }
        }
        val t0 = SystemClock.elapsedRealtime()
        cm.requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb, c.cb)
        try {
            if (!got.waitMs(15_000)) { s.fail("no cellular network within 15 s"); return@check }
            s.v("network_up_ms", SystemClock.elapsedRealtime() - t0)
            val caps = cm.getNetworkCapabilities(net)
            s.v("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            s.v("downstream_kbps", caps?.linkDownstreamBandwidthKbps)
            val lp = cm.getLinkProperties(net)
            s.v("ipv6", lp?.linkAddresses?.any { it.address is Inet6Address && !it.address.isLinkLocalAddress })
            val p = httpGet(net, PING_URL, timeoutMs = 10_000)
            s.v("generate_204_ms", p[2])
            val r = httpGet(net, "https://speed.cloudflare.com/__down?bytes=1000000", 1_000_000, 15_000)
            s.v("download_1mb_mbps", if (r[3] > 0) round1(r[1] * 8.0 / 1000.0 / r[3]) else null)
            s.expect(p[0] == 204L, "connectivity check returned ${p[0]}")
        } finally { cm.unregisterNetworkCallback(cb) }
    }

    private fun ims() = check("cell.ims", "IMS (VoLTE / VoWiFi) registration", Mode.PARALLEL, 20_000) { c, s ->
        tm(c)
        val subs = activeSubs(c)
        if (subs.isEmpty()) { s.skip("no active subscription"); return@check }
        var anyReg = false
        var anyKnown = false
        for (sub in subs.sortedBy { it.simSlotIndex }) {
            val r = s.sub("cell.ims.slot${sub.simSlotIndex}", "IMS SIM slot ${sub.simSlotIndex}")
            val mm = c.svc<android.telephony.ims.ImsManager>()?.getImsMmTelManager(sub.subscriptionId) ?: run { r.skip("no ImsManager"); continue }
            fun query(): Map<String, Any?> {
                val m = LinkedHashMap<String, Any?>()
                val l = CountDownLatch(2)
                val ex = Executors.newSingleThreadExecutor()
                try {
                    mm.getRegistrationState(ex) { st: Int -> m["registration"] = listOf("not_registered", "registering", "registered").getOrElse(st) { "$st" }; l.countDown() }
                    mm.getRegistrationTransportType(ex) { t: Int -> m["transport"] = when (t) { 1 -> "wwan"; 2 -> "wlan"; else -> "none" }; l.countDown() }
                    l.waitMs(4_000)
                } finally { ex.shutdown() }
                try { m["volte_setting"] = mm.isAdvancedCallingSettingEnabled } catch (_: Throwable) {}
                try { m["vowifi_setting"] = mm.isVoWiFiSettingEnabled } catch (_: Throwable) {}
                return m
            }
            var m: Map<String, Any?> = try { query() } catch (_: SecurityException) { emptyMap() }
            var via = "app"
            if (m["registration"] == null && c.priv.shell) {
                m = c.priv.withShellPermissions(
                    "android.permission.READ_PRECISE_PHONE_STATE", "android.permission.READ_PRIVILEGED_PHONE_STATE"
                ) { try { query() } catch (_: Throwable) { emptyMap() } } ?: emptyMap()
                via = "shell"
            }
            if (m["registration"] == null && c.priv.root) {
                // Proxy: an IMS PDN in CONNECTED state for this sub in telephony.registry.
                val reg = c.priv.runRoot("dumpsys telephony.registry", 10_000).orEmpty()
                val connected = Regex("""\[ApnSetting] [^,]*, \d+, \d+, ims,[^=]*= state: CONNECTED""", RegexOption.IGNORE_CASE).containsMatchIn(reg)
                m = mapOf("ims_pdn_connected_any_sub" to connected)
                via = "root-proxy"
            }
            for ((k, v) in m) r.v(k, v)
            r.v("via", via)
            when (m["registration"]) {
                "registered" -> { r.pass(); anyReg = true; anyKnown = true }
                "registering", "not_registered" -> {
                    anyKnown = true
                    if (m["volte_setting"] == false) r.skip("not registered; VoLTE setting off") else r.fail("IMS not registered")
                }
                else -> if (m["ims_pdn_connected_any_sub"] == true) { r.pass("IMS PDN connected (registration state needs shell)"); anyReg = true; anyKnown = true }
                        else r.skip("registration state needs privileged permission (run via adb instrument or root)")
            }
        }
        if (anyReg) s.pass() else if (anyKnown) s.fail("no subscription registered on IMS") else s.skip("IMS state unavailable without privilege")
    }

    private fun esim() = check("cell.esim", "eSIM (EuiccManager)", Mode.PARALLEL, 10_000) { c, s ->
        val feat = c.feature("android.hardware.telephony.euicc")
        s.v("feature", feat)
        val em = c.svc<EuiccManager>()
        s.v("enabled", em?.isEnabled)
        try { s.v("os_version", em?.euiccInfo?.osVersion) } catch (_: Throwable) {}
        if (!feat) { s.skip("no eUICC feature"); return@check }
        s.expect(em?.isEnabled == true, "EuiccManager not enabled (no LPA / eUICC HAL?)")
    }
}
