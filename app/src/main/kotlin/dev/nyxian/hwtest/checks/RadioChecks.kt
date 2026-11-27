package dev.nyxian.hwtest.checks

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.IntentFilter
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.SystemClock
import android.se.omapi.SEService
import dev.nyxian.hwtest.CheckDef
import dev.nyxian.hwtest.Ctx
import dev.nyxian.hwtest.Mode
import dev.nyxian.hwtest.Redact
import dev.nyxian.hwtest.SkipException
import dev.nyxian.hwtest.check
import dev.nyxian.hwtest.sleepMs
import dev.nyxian.hwtest.waitMs
import dev.nyxian.hwtest.waitUntil
import dev.nyxian.hwtest.withReceiver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

object RadioChecks {

    fun all(): List<CheckDef> = listOf(
        btAdapter(), btBonded(), btProfiles(), btLeScan(), btDiscovery(), btCodec(), btToggle(),
        nfc(), nfcSe(), nfcTag(),
    )

    // ---------------- Bluetooth ----------------

    private fun adapter(c: Ctx): BluetoothAdapter {
        if (!c.feature("android.hardware.bluetooth")) throw SkipException("no Bluetooth feature")
        return c.svc<BluetoothManager>()?.adapter ?: throw SkipException("no Bluetooth adapter")
    }

    private val btLock = Any()

    /** For active tests: turns BT on via shell/root if it was off, restoring later. */
    private fun ensureOn(c: Ctx, a: BluetoothAdapter) {
        if (a.isEnabled) return
        if (!c.priv.any || !c.opts.disruptive) throw SkipException("Bluetooth is off")
        synchronized(btLock) {
            if (c.shared["bt_was_off"] == null) {
                c.shared["bt_was_off"] = true
                c.onRestore("bluetooth off again") { btCmd(c, false); waitUntil(10_000) { !a.isEnabled } }
            }
        }
        btCmd(c, true)
        if (!waitUntil(15_000, 200) { a.isEnabled }) throw SkipException("Bluetooth is off and could not be enabled")
        sleepMs(1500)
    }

    private fun btCmd(c: Ctx, on: Boolean): String? {
        val r = c.priv.run("cmd bluetooth_manager ${if (on) "enable" else "disable"}", 10_000)
        if (r == null) return c.priv.run("svc bluetooth ${if (on) "enable" else "disable"}", 10_000)
        return r
    }

    private fun btAdapter() = check("bt", "Bluetooth adapter", Mode.SEQUENTIAL, 15_000) { c, s ->
        val a = adapter(c)
        c.needPerm(Manifest.permission.BLUETOOTH_CONNECT)
        s.v("enabled_at_start", a.isEnabled)
        try { ensureOn(c, a) } catch (_: SkipException) {}
        s.v("enabled", a.isEnabled)
        s.v("le_feature", c.feature("android.hardware.bluetooth_le"))
        s.v("le_2m_phy", a.isLe2MPhySupported)
        s.v("le_coded_phy", a.isLeCodedPhySupported)
        s.v("le_ext_adv", a.isLeExtendedAdvertisingSupported)
        s.v("le_periodic_adv", a.isLePeriodicAdvertisingSupported)
        s.v("le_max_adv_len", if (a.isEnabled) a.leMaximumAdvertisingDataLength else null)
        s.v("multi_adv", a.isMultipleAdvertisementSupported)
        s.v("offloaded_filtering", a.isOffloadedFilteringSupported)
        s.v("offloaded_batching", a.isOffloadedScanBatchingSupported)
        s.v("le_audio", a.isLeAudioSupported == BluetoothStatusCodesCompat.FEATURE_SUPPORTED)
        s.v("le_audio_broadcast_source", a.isLeAudioBroadcastSourceSupported == BluetoothStatusCodesCompat.FEATURE_SUPPORTED)
        s.v("le_audio_broadcast_assistant", a.isLeAudioBroadcastAssistantSupported == BluetoothStatusCodesCompat.FEATURE_SUPPORTED)
        // Address: apps get a dummy value; privileged tiers read the real one. Never reported.
        @Suppress("HardwareIds") val appAddr = try { a.address } catch (_: Throwable) { null }
        var readable = appAddr != null && appAddr != "02:00:00:00:00:00"
        var via = "app"
        if (!readable && c.priv.any) {
            val v = c.priv.runShellFirst("settings get secure bluetooth_address", 5_000)?.trim()
            readable = v != null && Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}").matches(v) && v != "00:00:00:00:00:00"
            via = c.priv.tier
        }
        s.v("address_readable", readable)
        s.v("address_via", via)
        when {
            !a.isEnabled -> s.skip("Bluetooth is off")
            !readable && via != "app" -> s.fail("Bluetooth address not readable / invalid")
            else -> s.pass()
        }
    }

    private fun btBonded() = check("bt.bonded", "Bluetooth bonded devices", Mode.SEQUENTIAL, 10_000) { c, s ->
        val a = adapter(c)
        c.needPerm(Manifest.permission.BLUETOOTH_CONNECT)
        try { ensureOn(c, a) } catch (_: SkipException) {}
        if (!a.isEnabled) { s.skip("Bluetooth is off"); return@check }
        val b = a.bondedDevices.orEmpty()
        s.v("count", b.size)
        s.v("types", b.groupBy { when (it.type) { BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"; BluetoothDevice.DEVICE_TYPE_LE -> "le"; BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"; else -> "unknown" } }.mapValues { it.value.size })
        s.pass()
    }

    private val profiles = linkedMapOf(
        "a2dp" to BluetoothProfile.A2DP, "headset" to BluetoothProfile.HEADSET, "hearing_aid" to BluetoothProfile.HEARING_AID,
        "le_audio" to BluetoothProfile.LE_AUDIO, "hid_device" to BluetoothProfile.HID_DEVICE,
    )

    private fun btProfiles() = check("bt.profiles", "Bluetooth profile proxies", Mode.SEQUENTIAL, 20_000) { c, s ->
        val a = adapter(c)
        c.needPerm(Manifest.permission.BLUETOOTH_CONNECT)
        try { ensureOn(c, a) } catch (_: SkipException) {}
        if (!a.isEnabled) { s.skip("Bluetooth is off"); return@check }
        val got = java.util.concurrent.ConcurrentHashMap<String, Any>()
        val proxies = java.util.concurrent.ConcurrentHashMap<Int, BluetoothProfile>()
        val latch = CountDownLatch(profiles.size)
        val t0 = SystemClock.elapsedRealtime()
        for ((name, id) in profiles) {
            val ok = try {
                a.getProfileProxy(c.app, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                        proxies[p] = proxy
                        got[name] = mapOf("connected_devices" to (try { proxy.connectedDevices.size } catch (_: Throwable) { -1 }), "bind_ms" to SystemClock.elapsedRealtime() - t0)
                        latch.countDown()
                    }
                    override fun onServiceDisconnected(p: Int) {}
                }, id)
            } catch (_: Throwable) { false }
            if (!ok) { got[name] = "unavailable"; latch.countDown() }
        }
        latch.waitMs(15_000)
        for ((name, _) in profiles) got.putIfAbsent(name, "no proxy within 15 s")
        for ((p, proxy) in proxies) try { a.closeProfileProxy(p, proxy) } catch (_: Throwable) {}
        val ordered = profiles.keys.associateWith { got[it] }
        s.v("profiles", ordered)
        c.shared["bt_a2dp_connected"] = ((got["a2dp"] as? Map<*, *>)?.get("connected_devices") as? Int ?: 0) > 0
        val core = listOf("a2dp", "headset")
        val missing = core.filter { got[it] !is Map<*, *> }
        val byTest = c.shared["bt_was_off"] == true
        if (byTest) s.v("enabled_by_test", true)
        if (missing.isEmpty()) s.pass()
        else s.fail("profile proxy not obtainable: ${missing.joinToString()}" +
            if (byTest) " (Bluetooth was off and enabled by this test via cmd bluetooth_manager; check again with Bluetooth enabled from the UI)" else "")
    }

    private fun btLeScan() = check("bt.le_scan", "Bluetooth LE scan", Mode.SEQUENTIAL, 25_000) { c, s ->
        val a = adapter(c)
        c.needPerm(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.ACCESS_FINE_LOCATION)
        ensureOn(c, a)
        val scanner = a.bluetoothLeScanner ?: run { s.fail("no LE scanner"); return@check }
        val seen = java.util.concurrent.ConcurrentHashMap<String, Int>()
        var err = 0
        val first = CountDownLatch(1)
        val t0 = SystemClock.elapsedRealtime()
        var firstMs = -1L
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                if (firstMs < 0) firstMs = SystemClock.elapsedRealtime() - t0
                seen[r.device.address.hashCode().toString()] = maxOf(seen[r.device.address.hashCode().toString()] ?: -200, r.rssi)
                first.countDown()
            }
            override fun onScanFailed(errorCode: Int) { err = errorCode; first.countDown() }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setLegacy(false).build(), cb)
        try { sleepMs(7_000) } finally { try { scanner.stopScan(cb) } catch (_: Throwable) {} }
        s.v("devices", seen.size)
        s.v("first_result_ms", firstMs)
        s.v("best_rssi", seen.values.maxOrNull())
        when {
            err != 0 -> s.fail("scan failed, error $err")
            seen.isEmpty() -> s.user("no BLE devices found in 7 s (none nearby?)")
            else -> s.pass()
        }
    }

    private fun btDiscovery() = check("bt.discovery", "Bluetooth classic discovery", Mode.SEQUENTIAL, 30_000) { c, s ->
        val a = adapter(c)
        c.needPerm(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.ACCESS_FINE_LOCATION)
        ensureOn(c, a)
        val found = java.util.concurrent.ConcurrentHashMap<Int, Int>()
        val finished = CountDownLatch(1)
        var started = false
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND); addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED); addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
        }
        val t0 = SystemClock.elapsedRealtime()
        c.withReceiver(f, { i ->
            when (i.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    if (d != null) found[d.address.hashCode()] = d.type
                }
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> started = true
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> finished.countDown()
            }
        }) {
            if (a.isDiscovering) a.cancelDiscovery()
            val ok = a.startDiscovery()
            s.v("start_accepted", ok)
            if (ok) finished.waitMs(15_000)
            if (a.isDiscovering) a.cancelDiscovery()
        }
        s.v("discovery_started", started)
        s.v("duration_ms", SystemClock.elapsedRealtime() - t0)
        s.v("devices", found.size)
        s.v("classic_or_dual", found.values.count { it == BluetoothDevice.DEVICE_TYPE_CLASSIC || it == BluetoothDevice.DEVICE_TYPE_DUAL })
        if (!started) s.fail("discovery did not start") else s.pass()
    }

    private fun btCodec() = check("bt.codec", "Bluetooth audio codec", Mode.SEQUENTIAL, 15_000) { c, s ->
        val a = adapter(c)
        if (!a.isEnabled) { s.skip("Bluetooth is off"); return@check }
        if (c.shared["bt_a2dp_connected"] != true) { s.skip("no A2DP device connected"); return@check }
        if (!c.priv.any) { s.skip("codec info needs shell/root (dumpsys bluetooth_manager)"); return@check }
        val d = c.priv.run("dumpsys bluetooth_manager", 15_000).orEmpty()
        val keys = listOf("Current Codec", "mCodecConfig", "codecName", "codec_type", "Codec Type", "Sample Rate", "Bits Per Sample", "LDAC", "aptX", "Codec:", "A2DP Codec State")
        val lines = Redact.lines(d).map { it.trim() }.filter { l -> keys.any { l.contains(it) } }.distinct().take(16)
        s.v("codec_lines", lines)
        if (lines.isEmpty()) s.skip("no codec lines in dumpsys") else s.pass()
    }

    private fun btToggle() = check("bt.toggle", "Bluetooth off/on cycle", Mode.DISRUPTIVE, 60_000) { c, s ->
        val a = adapter(c)
        if (!c.opts.disruptive) { s.skip("disruptive tests not opted in"); return@check }
        if (!c.priv.any) { s.skip("needs shell/root (apps targeting API 33+ cannot toggle Bluetooth)"); return@check }
        val wasOn = a.isEnabled
        val a2dp = c.shared["bt_a2dp_connected"] == true
        fun cycle(on: Boolean): Long {
            val t0 = SystemClock.elapsedRealtime()
            btCmd(c, on)
            return if (waitUntil(20_000, 100) { a.isEnabled == on && a.state == (if (on) BluetoothAdapter.STATE_ON else BluetoothAdapter.STATE_OFF) }) SystemClock.elapsedRealtime() - t0 else -1
        }
        if (wasOn) {
            val off = cycle(false); s.v("off_ms", off)
            sleepMs(1000)
            val on = cycle(true); s.v("on_ms", on)
            if (a2dp && on > 0) {
                val back = waitUntil(15_000, 500) { a.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED }
                s.v("a2dp_reconnected", back)
            }
            if (off < 0 || on < 0) s.fail("state change timed out (off ${off}ms, on ${on}ms)") else s.pass()
        } else {
            val on = cycle(true); s.v("on_ms", on)
            sleepMs(1000)
            val off = cycle(false); s.v("off_ms", off)
            if (off < 0 || on < 0) s.fail("state change timed out (on ${on}ms, off ${off}ms)") else s.pass()
        }
        s.v("restored", a.isEnabled == wasOn)
        if (a.isEnabled != wasOn) { btCmd(c, wasOn); waitUntil(10_000) { a.isEnabled == wasOn } }
    }

    // ---------------- NFC ----------------

    private fun nfcAdapter(c: Ctx): NfcAdapter {
        if (!c.feature("android.hardware.nfc")) throw SkipException("no NFC feature")
        return NfcAdapter.getDefaultAdapter(c.app) ?: throw SkipException("no NFC adapter")
    }

    private fun nfc() = check("nfc", "NFC adapter", Mode.PARALLEL, 10_000) { c, s ->
        val n = nfcAdapter(c)
        s.v("enabled", n.isEnabled)
        s.v("secure_nfc_supported", n.isSecureNfcSupported)
        if (n.isSecureNfcSupported) s.v("secure_nfc_enabled", n.isSecureNfcEnabled)
        s.v("hce", c.feature("android.hardware.nfc.hce"))
        s.v("hcef", c.feature("android.hardware.nfc.hcef"))
        s.v("uicc", c.feature("android.hardware.nfc.uicc"))
        s.v("ese", c.feature("android.hardware.nfc.ese"))
        try { s.v("observe_mode", n.isObserveModeSupported) } catch (_: Throwable) {}
        try { s.v("reader_option", n.isReaderOptionSupported) } catch (_: Throwable) {}
        if (n.isEnabled) s.pass() else s.user("NFC is off - turn it on to test")
    }

    private fun nfcSe() = check("nfc.se", "Secure elements (OMAPI)", Mode.PARALLEL, 15_000) { c, s ->
        if (!c.feature("android.hardware.se.omapi.uicc") && !c.feature("android.hardware.se.omapi.ese") && !c.feature("android.hardware.nfc"))
            throw SkipException("no OMAPI feature")
        val ex = Executors.newSingleThreadExecutor()
        val ready = CountDownLatch(1)
        val se = SEService(c.app, ex) { ready.countDown() }
        try {
            if (!ready.waitMs(8_000)) { s.fail("SEService did not connect"); return@check }
            val readers = se.readers
            s.v("readers", readers.map { mapOf("name" to it.name, "present" to (try { it.isSecureElementPresent } catch (_: Throwable) { null })) })
            s.v("omapi_uicc", c.feature("android.hardware.se.omapi.uicc"))
            s.v("omapi_ese", c.feature("android.hardware.se.omapi.ese"))
            s.v("version", se.version)
            if (readers.isEmpty()) s.skip("no OMAPI readers") else s.pass()
        } finally { try { se.shutdown() } catch (_: Throwable) {}; ex.shutdown() }
    }

    private fun nfcTag() = check("nfc.tag", "NFC tag read", Mode.INTERACTIVE, 90_000) { c, s ->
        val n = nfcAdapter(c)
        if (!n.isEnabled) { s.skip("NFC is off"); return@check }
        if (!c.opts.interactive) { s.user("non-interactive run; hold a tag to test"); return@check }
        val got = CountDownLatch(1)
        var tag: Tag? = null
        val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V
        c.ui.prompt("nfc", "Hold an NFC tag or card to the back of the phone")
        try {
            c.ui.onUi { act -> n.enableReaderMode(act, { t -> tag = t; got.countDown() }, flags, null) }
            val t0 = SystemClock.elapsedRealtime()
            if (!got.waitMs(c.opts.userTimeoutMs)) { s.user("no tag presented within ${c.opts.userTimeoutMs / 1000}s"); return@check }
            s.v("detect_ms", SystemClock.elapsedRealtime() - t0)
            s.v("techs", tag?.techList?.map { it.substringAfterLast('.') })
            s.v("id_len", tag?.id?.size)
            s.pass()
        } finally {
            c.ui.prompt("nfc", null)
            try { c.ui.onUi { act -> n.disableReaderMode(act) } } catch (_: Throwable) {}
        }
    }
}

/** BluetoothStatusCodes.FEATURE_SUPPORTED without importing the whole class in signatures. */
object BluetoothStatusCodesCompat { const val FEATURE_SUPPORTED = android.bluetooth.BluetoothStatusCodes.FEATURE_SUPPORTED }
