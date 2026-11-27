package dev.nyxian.hwtest.checks

import android.app.ActivityManager
import android.content.Intent
import android.hardware.ConsumerIrManager
import android.hardware.usb.UsbManager
import android.media.MediaDrm
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import dev.nyxian.hwtest.CheckDef
import dev.nyxian.hwtest.Ctx
import dev.nyxian.hwtest.Mode
import dev.nyxian.hwtest.Priv
import dev.nyxian.hwtest.SkipException
import dev.nyxian.hwtest.check
import dev.nyxian.hwtest.round1
import dev.nyxian.hwtest.round2
import dev.nyxian.hwtest.sleepMs
import dev.nyxian.hwtest.stickyIntent
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.UUID

object SystemChecks {

    fun all(): List<CheckDef> = listOf(battery(), storage(), ram(), cpu(), thermal(), usb(), ir(), widevine(), keystore(), strongbox())

    private fun battery() = check("battery", "Battery and charging", Mode.PARALLEL, 15_000) { c, s ->
        val i = stickyIntent(c.app, Intent.ACTION_BATTERY_CHANGED) ?: run { s.fail("no ACTION_BATTERY_CHANGED"); return@check }
        val bm = c.svc<BatteryManager>()!!
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plug = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val health = i.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)
        val volt = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        s.v("level_pct", if (scale > 0) level * 100 / scale else level)
        s.v("status", mapOf(2 to "charging", 3 to "discharging", 4 to "not_charging", 5 to "full", 1 to "unknown")[status] ?: status)
        s.v("plugged", when (plug) { 0 -> "none"; BatteryManager.BATTERY_PLUGGED_AC -> "ac"; BatteryManager.BATTERY_PLUGGED_USB -> "usb"; BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"; BatteryManager.BATTERY_PLUGGED_DOCK -> "dock"; else -> plug })
        val healthName = mapOf(2 to "good", 3 to "overheat", 4 to "dead", 5 to "over_voltage", 6 to "failure", 7 to "cold", 1 to "unknown")[health] ?: "$health"
        s.v("health", healthName)
        s.v("voltage_mv", volt)
        s.v("temperature_c", if (temp != Int.MIN_VALUE) temp / 10.0 else null)
        s.v("technology", i.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY))
        s.v("cycle_count", i.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1))
        s.v("charging_state", i.getIntExtra("android.os.extra.CHARGING_STATUS", -1))
        s.v("is_charging", bm.isCharging)
        val currents = ArrayList<Int>()
        repeat(6) {
            currents += bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            sleepMs(500)
        }
        s.v("current_now_ua_samples", currents)
        s.v("current_avg_ua", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE))
        s.v("charge_counter_uah", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER))
        s.v("capacity_pct", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
        s.v("energy_counter_nwh", bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER))
        s.v("charge_time_remaining_s", bm.computeChargeTimeRemaining().let { if (it > 0) it / 1000 else it })
        val problems = ArrayList<String>()
        if (level < 0) problems += "level unreadable"
        if (healthName in setOf("overheat", "dead", "over_voltage", "failure")) problems += "health=$healthName"
        if (volt !in 2500..5000) problems += "voltage ${volt}mV out of range"
        if (temp != Int.MIN_VALUE && (temp < -100 || temp > 500)) problems += "temperature ${temp / 10.0}C out of range"
        if (currents.all { it == 0 || it == Int.MIN_VALUE }) problems += "current_now always 0/unsupported"
        if (problems.isEmpty()) s.pass() else s.fail(problems.joinToString("; "))
    }

    private fun storage() = check("storage", "Storage", Mode.PARALLEL, 40_000) { c, s ->
        val st = StatFs(Environment.getDataDirectory().path)
        s.v("data_total_gb", round1(st.totalBytes / 1e9))
        s.v("data_free_gb", round1(st.availableBytes / 1e9))
        val sm = c.svc<StorageManager>()!!
        s.v("volumes", sm.storageVolumes.map { mapOf("primary" to it.isPrimary, "removable" to it.isRemovable, "emulated" to it.isEmulated, "state" to it.state) })
        s.v("external_state", Environment.getExternalStorageState())
        s.v("fbe", Priv.getprop("ro.crypto.type"))
        s.v("fs_data", Priv.getprop("ro.crypto.state"))
        // Sequential write + read of 32 MB in the app's cache dir (deleted afterwards).
        val f = File(c.app.cacheDir, "hwtest-io.bin")
        try {
            val buf = ByteArray(1 shl 20) { (it * 31).toByte() }
            val t0 = SystemClock.elapsedRealtimeNanos()
            FileOutputStream(f).use { o -> repeat(32) { o.write(buf) }; o.fd.sync() }
            val w = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9
            val t1 = SystemClock.elapsedRealtimeNanos()
            RandomAccessFile(f, "r").use { r -> while (r.read(buf) > 0) { } }
            val rd = (SystemClock.elapsedRealtimeNanos() - t1) / 1e9
            s.v("seq_write_mbps", round1(32 / w))
            s.v("seq_read_cached_mbps", round1(32 / rd))
            s.expect(st.availableBytes > 500_000_000L, "less than 500 MB free")
        } finally { f.delete() }
    }

    private fun ram() = check("ram", "Memory", Mode.PARALLEL, 10_000) { c, s ->
        val am = c.svc<ActivityManager>()!!
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        s.v("total_mb", mi.totalMem / 1_048_576)
        s.v("avail_mb", mi.availMem / 1_048_576)
        s.v("threshold_mb", mi.threshold / 1_048_576)
        s.v("low_memory", mi.lowMemory)
        s.v("advertised_mb", mi.advertisedMem / 1_048_576)
        s.v("memory_class_mb", am.memoryClass)
        s.v("low_ram_device", am.isLowRamDevice)
        val meminfo = try { File("/proc/meminfo").readLines() } catch (_: Throwable) { emptyList() }
        fun kb(k: String) = meminfo.firstOrNull { it.startsWith("$k:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()
        kb("SwapTotal")?.let { s.v("swap_total_mb", it / 1024) }
        kb("SwapFree")?.let { s.v("swap_free_mb", it / 1024) }
        kb("Cached")?.let { s.v("cached_mb", it / 1024) }
        s.expect(mi.totalMem > 0, "total memory 0")
    }

    private fun cpu() = check("cpu", "CPU", Mode.PARALLEL, 20_000) { c, s ->
        s.v("abis", Build.SUPPORTED_ABIS.toList())
        val n = Runtime.getRuntime().availableProcessors()
        s.v("cores_available", n)
        fun rd(p: String) = c.priv.readFile(p)?.trim()?.takeIf { it.isNotEmpty() }
        s.v("online", rd("/sys/devices/system/cpu/online"))
        s.v("possible", rd("/sys/devices/system/cpu/possible"))
        val freqs = LinkedHashMap<String, Any?>()
        for (i in 0 until 16) {
            val base = "/sys/devices/system/cpu/cpu$i/cpufreq"
            if (!File("/sys/devices/system/cpu/cpu$i").exists()) break
            val max = rd("$base/cpuinfo_max_freq")?.toLongOrNull()
            val cur = rd("$base/scaling_cur_freq")?.toLongOrNull()
            val gov = rd("$base/scaling_governor")
            freqs["cpu$i"] = mapOf("max_mhz" to max?.div(1000), "cur_mhz" to cur?.div(1000), "governor" to gov)
        }
        s.v("freq", freqs)
        // Small integer benchmark (single thread, 400 ms) to catch stuck-at-low-frequency governors.
        fun bench(ms: Long): Long {
            var x = 1L; var it = 0L
            val end = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < end) { for (k in 0 until 10_000) { x = x * 6364136223846793005L + 1442695040888963407L }; it++ }
            if (x == 42L) it++
            return it
        }
        bench(150)
        s.v("bench_single_kops", bench(400))
        val threads = (0 until n).map { Thread { bench(400) } }
        val t0 = SystemClock.elapsedRealtime()
        threads.forEach { it.start() }; threads.forEach { it.join() }
        s.v("bench_multi_wall_ms", SystemClock.elapsedRealtime() - t0)
        s.v("perf_class", Build.VERSION.MEDIA_PERFORMANCE_CLASS)
        s.expect(n > 0, "no CPUs")
    }

    private fun thermal() = check("thermal", "Thermal status", Mode.BACKGROUND, 10_000) { c, s ->
        val pm = c.svc<PowerManager>()!!
        val st = pm.currentThermalStatus
        val names = listOf("none", "light", "moderate", "severe", "critical", "emergency", "shutdown")
        s.v("status", names.getOrElse(st) { "$st" })
        s.v("headroom_10s", pm.getThermalHeadroom(10).let { if (it.isNaN()) null else round2(it.toDouble()) })
        s.v("power_save", pm.isPowerSaveMode)
        s.v("sustained_perf_supported", pm.isSustainedPerformanceModeSupported)
        if (st >= PowerManager.THERMAL_STATUS_SEVERE) s.fail("thermal status ${names.getOrElse(st) { "$st" }}") else s.pass()
    }

    private fun usb() = check("usb", "USB", Mode.PARALLEL, 10_000) { c, s ->
        val um = c.svc<UsbManager>()
        s.v("host_feature", c.feature("android.hardware.usb.host"))
        s.v("accessory_feature", c.feature("android.hardware.usb.accessory"))
        val st = stickyIntent(c.app, "android.hardware.usb.action.USB_STATE")
        if (st != null) {
            val ex = st.extras
            s.v("connected", ex?.getBoolean("connected"))
            s.v("configured", ex?.getBoolean("configured"))
            val funcs = ex?.keySet()?.filter { k -> ex.get(k) == true && k !in setOf("connected", "configured", "host_connected", "unlocked") }
            s.v("functions", funcs)
            s.v("host_connected", ex?.getBoolean("host_connected"))
        }
        s.v("host_devices", um?.deviceList?.size ?: 0)
        s.v("accessories", um?.accessoryList?.size ?: 0)
        c.priv.run("dumpsys usb", 10_000)?.let { d ->
            val keys = listOf("mCurrentFunctions", "mUsbDataEnabled", "current_mode", "current_power_role", "current_data_role", "supported_modes", "contaminant", "usb_speed", "mHideUsbNotification")
            s.v("dumpsys_usb", d.lines().map { it.trim() }.filter { l -> keys.any { l.contains(it, true) } }.distinct().take(20))
        }
        s.pass()
    }

    private fun ir() = check("ir", "IR blaster", Mode.PARALLEL, 10_000) { c, s ->
        val ir = c.svc<ConsumerIrManager>()
        if (ir == null || !ir.hasIrEmitter()) { s.skip("no IR emitter"); return@check }
        val ranges = ir.carrierFrequencies?.map { "${it.minFrequency}-${it.maxFrequency}" }
        s.v("carrier_frequencies_hz", ranges)
        // Short meaningless 38 kHz burst (not a valid remote code) to exercise the HAL.
        try {
            ir.transmit(38_000, intArrayOf(600, 600, 600, 600))
            s.v("transmit", "ok")
            s.pass()
        } catch (t: Throwable) { s.fail("transmit failed: ${t.javaClass.simpleName} ${t.message}") }
    }

    private val WIDEVINE: UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
    private val CLEARKEY: UUID = UUID.fromString("e2719d58-a985-b3c9-781a-b030af78d30e")

    private fun widevine() = check("drm.widevine", "Widevine DRM", Mode.PARALLEL, 15_000) { c, s ->
        s.v("clearkey_supported", MediaDrm.isCryptoSchemeSupported(CLEARKEY))
        if (!MediaDrm.isCryptoSchemeSupported(WIDEVINE)) { s.fail("Widevine not supported"); return@check }
        val d = MediaDrm(WIDEVINE)
        try {
            val lvl = d.getPropertyString("securityLevel")
            s.v("security_level", lvl)
            for (p in listOf("vendor", "version", "algorithms", "hdcpLevel", "maxHdcpLevel", "oemCryptoApiVersion", "systemId")) {
                try { s.v(p, d.getPropertyString(p)) } catch (_: Throwable) {}
            }
            s.v("connected_hdcp", d.connectedHdcpLevel)
            s.v("max_hdcp", d.maxHdcpLevel)
            s.v("max_sessions", d.maxSessionCount)
            val ses = try { d.openSession().also { d.closeSession(it) }; "ok" }
                catch (_: android.media.NotProvisionedException) { "not_provisioned" }
                catch (t: Throwable) { "failed: ${t.javaClass.simpleName}" }
            s.v("open_session", ses)
            when {
                ses == "not_provisioned" && lvl == "L1" -> s.pass("L1; session needs online provisioning (not attempted, normal before first DRM app use)")
                ses != "ok" && ses != "not_provisioned" -> s.fail("cannot open a DRM session ($ses)")
                lvl == "L1" -> s.pass()
                else -> s.fail("security level $lvl (L1 expected on certified hardware)")
            }
        } finally { d.close() }
    }

    private const val KS_ALIAS = "hwtest-attest"
    private const val KS_ALIAS_SB = "hwtest-strongbox"

    private fun keystore() = check("keystore", "Hardware keystore + attestation", Mode.PARALLEL, 30_000) { c, s ->
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            val t0 = SystemClock.elapsedRealtime()
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            kpg.initialize(
                KeyGenParameterSpec.Builder(KS_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setAttestationChallenge("hwtest".toByteArray())
                    .build()
            )
            val kp = kpg.generateKeyPair()
            s.v("keygen_ms", SystemClock.elapsedRealtime() - t0)
            val info = KeyFactory.getInstance(kp.private.algorithm, "AndroidKeyStore").getKeySpec(kp.private, KeyInfo::class.java)
            val lvl = when (info.securityLevel) {
                KeyProperties.SECURITY_LEVEL_SOFTWARE -> "software"
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "tee"
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> "strongbox"
                KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE -> "unknown_secure"
                else -> "${info.securityLevel}"
            }
            s.v("key_security_level", lvl)
            val chain = ks.getCertificateChain(KS_ALIAS)
            s.v("attestation_chain_len", chain?.size ?: 0)
            val leaf = chain?.firstOrNull() as? X509Certificate
            val ext = leaf?.getExtensionValue("1.3.6.1.4.1.11129.2.1.17")
            if (ext != null) {
                val a = Attestation.parse(ext)
                for ((k, v) in a) s.v("att_$k", v)
            } else s.v("attestation_extension", "missing")
            val root = chain?.lastOrNull() as? X509Certificate
            s.v("root_is_google", root?.let { Attestation.isGoogleRoot(it) })
            s.v("rkp_provisioned", chain?.any { (it as X509Certificate).issuerX500Principal.name.contains("Droid CA", true) })
            val problems = ArrayList<String>()
            if (lvl == "software") problems += "key is software-backed"
            if (ext == null) problems += "no attestation extension"
            if (problems.isEmpty()) s.pass() else s.fail(problems.joinToString("; "))
        } finally {
            try { ks.deleteEntry(KS_ALIAS) } catch (_: Throwable) {}
        }
    }

    private fun strongbox() = check("keystore.strongbox", "StrongBox keystore", Mode.PARALLEL, 30_000) { c, s ->
        val feat = c.feature("android.hardware.strongbox_keystore")
        s.v("feature", feat)
        if (!feat) { s.skip("no StrongBox feature"); return@check }
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            val t0 = SystemClock.elapsedRealtime()
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            kpg.initialize(
                KeyGenParameterSpec.Builder(KS_ALIAS_SB, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setIsStrongBoxBacked(true)
                    .build()
            )
            kpg.generateKeyPair()
            s.v("keygen_ms", SystemClock.elapsedRealtime() - t0)
            s.pass()
        } catch (e: StrongBoxUnavailableException) {
            s.fail("feature declared but StrongBox unavailable")
        } finally {
            try { ks.deleteEntry(KS_ALIAS_SB) } catch (_: Throwable) {}
        }
    }
}

/** Minimal DER parser for the Android key attestation extension (KeyDescription). */
object Attestation {
    private class Tlv(val tagClass: Int, val tag: Int, val constructed: Boolean, val value: ByteArray)

    private fun readAll(b: ByteArray): List<Tlv> {
        val out = ArrayList<Tlv>(); var i = 0
        while (i < b.size) {
            val first = b[i++].toInt() and 0xff
            val cls = first shr 6; val cons = (first and 0x20) != 0
            var tag = first and 0x1f
            if (tag == 0x1f) { tag = 0; while (true) { val x = b[i++].toInt() and 0xff; tag = (tag shl 7) or (x and 0x7f); if (x and 0x80 == 0) break } }
            var len = b[i++].toInt() and 0xff
            if (len and 0x80 != 0) { val n = len and 0x7f; len = 0; repeat(n) { len = (len shl 8) or (b[i++].toInt() and 0xff) } }
            out += Tlv(cls, tag, cons, b.copyOfRange(i, i + len)); i += len
        }
        return out
    }

    private fun int(v: ByteArray): Long { var x = 0L; for (by in v) x = (x shl 8) or (by.toLong() and 0xff); return x }

    private val secLevel = mapOf(0L to "software", 1L to "tee", 2L to "strongbox")
    private val bootState = mapOf(0L to "verified", 1L to "self_signed", 2L to "unverified", 3L to "failed")

    fun parse(extOctet: ByteArray): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        try {
            val inner = readAll(extOctet).first().value          // OCTET STRING wrapper
            val seq = readAll(readAll(inner).first().value)        // KeyDescription SEQUENCE
            m["version"] = int(seq[0].value)
            m["attestation_security"] = secLevel[int(seq[1].value)]
            m["keymint_version"] = int(seq[2].value)
            m["keymint_security"] = secLevel[int(seq[3].value)]
            val hw = readAll(seq[7].value)
            for (t in hw) {
                when (t.tag) {
                    704 -> { // RootOfTrust
                        val r = readAll(readAll(t.value).first().value)
                        m["device_locked"] = r.getOrNull(1)?.value?.firstOrNull()?.toInt()?.let { it != 0 }
                        m["verified_boot_state"] = r.getOrNull(2)?.let { bootState[int(it.value)] }
                    }
                    705 -> m["os_version"] = int(readAll(t.value).first().value)
                    706 -> m["os_patch_level"] = int(readAll(t.value).first().value)
                    718 -> m["vendor_patch_level"] = int(readAll(t.value).first().value)
                    719 -> m["boot_patch_level"] = int(readAll(t.value).first().value)
                }
            }
        } catch (t: Throwable) { m["parse_error"] = t.javaClass.simpleName }
        return m
    }

    // Heuristic by subject: Google attestation roots use serialNumber=f92009e853b6b045 (RSA) or a "Key Attestation CA1" name.
    fun isGoogleRoot(c: X509Certificate): Boolean {
        val subj = c.subjectX500Principal.name
        return subj.contains("f92009e853b6b045") || subj.contains("Key Attestation CA1", true) || subj.contains("Droid CA1", true) ||
            c.issuerX500Principal.name.contains("f92009e853b6b045")
    }
}
