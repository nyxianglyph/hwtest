package dev.nyxian.hwtest.fastcharge

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import dev.nyxian.hwtest.Priv
import dev.nyxian.hwtest.Redact
import dev.nyxian.hwtest.Report
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Fast-charge check: samples the charger / charge pump / fuel gauge sysfs nodes every 2 s for
 * 60 s after plug-in, then reads services, dumpsys battery, dmesg and avc lines.
 * Strictly read-only: only `grep`/`cat`/`dmesg`/`logcat -d`/`getprop`/`dumpsys` are run.
 */
object FastCharge {
    const val INTERVAL_MS = 2_000L
    const val RUN_MS = 60_000L
    const val WAIT_PLUG_MS = 90_000L

    private const val PS = "/sys/class/power_supply"
    private const val PDA = "/sys/class/Charging_Adapter/pd_adapter"

    /** key -> absolute path. Keys are "<dir>/<node>". No serial nodes (bms/soh_sn etc.) are listed. */
    val NODES: LinkedHashMap<String, String> = LinkedHashMap<String, String>().apply {
        fun add(dir: String, base: String, vararg n: String) { for (x in n) put("$dir/$x", "$base/$x") }
        add("usb", "$PS/usb", "online", "real_type", "pd_type", "pd_authentication", "pd_verifying", "pd_verify_done",
            "quick_charge_type", "power_max", "apdo_max", "input_current_now", "voltage_now", "voltage_max",
            "connector_temp", "typec_mode", "ffc_enable", "cp_sm_run_state")
        add("cp_master", "$PS/cp_master", "online", "cp_vbus", "cp_ibus", "cp_tdie")
        add("cp_slave", "$PS/cp_slave", "online", "cp_ibus")
        add("bms", "$PS/bms", "current_now", "voltage_now", "temp", "fastcharge_mode")
        add("battery", "$PS/battery", "capacity", "status", "input_suspend", "constant_charge_current")
        add("mtk-master-charger", "$PS/mtk-master-charger", "input_current_limit", "constant_charge_current_max")
        add("pd_adapter", PDA, "adapter_id", "adapter_svid", "current_state", "usbpd_verifed", "verify_process",
            "pdo1", "pdo2", "pdo3", "pdo4", "pdo5", "pdo6", "pdo7")
    }

    /**
     * Read once at the end, not per sample: on degas each read takes ~0.5 s (the driver asks the
     * adapter over PD), which would slow sampling and could disturb the verification handshake.
     */
    val ONCE = setOf("pd_adapter/adapter_id", "pd_adapter/adapter_svid")
    private val POLLED get() = NODES.filterKeys { it !in ONCE }

    private val SERVICES = listOf("batterysecret", "charge_logger", "mi_thermald", "micharge-hal", "batteryantiaging")
    private const val DMESG_PAT = "CHARGE_LOOP|pd_authentication|authentic|verify|batterysecret|pd_cp|apdo|pps"

    class Sample(
        val t: Long,                    // ms since run start
        val v: Map<String, String>,     // sysfs values (raw)
        val plugged: Int,               // BatteryManager EXTRA_PLUGGED
        val bmStatus: Int,
        val maxUa: Int, val maxUv: Int, // framework EXTRA_MAX_CHARGING_CURRENT / VOLTAGE
        val bmCurUa: Long, val bmCc: Long, val bmMv: Int, val bmLevel: Int,
    ) {
        fun s(k: String) = v[k]?.trim().orEmpty()
        fun l(k: String): Long? = s(k).toLongOrNull()
        fun i(k: String): Int? = s(k).toIntOrNull()
        val isPlugged get() = plugged != 0 || i("usb/online") == 1
        val auth get() = i("usb/pd_authentication") == 1
        val pump get() = i("cp_master/online") == 1
        val pumpSlave get() = i("cp_slave/online") == 1
        val batUa: Long? get() = l("bms/current_now") ?: bmCurUa.takeIf { it != Long.MIN_VALUE && it != 0L }
        val batUv: Long? get() = l("bms/voltage_now") ?: bmMv.takeIf { it > 0 }?.let { it * 1000L }
        val vbusMv get() = l("usb/voltage_now")
        val ibusMa get() = l("usb/input_current_now")
        val usbInW: Double? get() { val v = vbusMv ?: return null; val i = ibusMa ?: return null; return v * i / 1e6 }
        val cpInW: Double? get() {
            if (!pump) return null
            val v = l("cp_master/cp_vbus") ?: return null
            val i = (l("cp_master/cp_ibus") ?: 0) + (if (pumpSlave) l("cp_slave/cp_ibus") ?: 0 else 0)
            return v * i / 1e6
        }
        val inW: Double? get() = listOfNotNull(usbInW, cpInW).maxOrNull()
        val pdSeen: Boolean get() = s("usb/real_type").uppercase().contains("PD") ||
            s("pd_adapter/current_state").uppercase().contains("READY") ||
            (1..7).any { n -> s("pd_adapter/pdo$n").let { it.isNotEmpty() && it.trim('0').isNotEmpty() } } ||
            (l("usb/apdo_max") ?: 0) > 0
        val fwW: Double get() {
            val uv = if (maxUv <= 0) 5_000_000 else maxUv
            return if (maxUa <= 0) 0.0 else (maxUa / 1000.0) * (uv / 1000.0) / 1e6
        }
    }

    interface Listener { fun onSample(s: Sample, phase: String); fun onDone(r: Result) }

    class Result(val txt: String, val json: JSONObject, val txtFile: File?, val verdict: String)

    @Volatile var running: Runner? = null
        private set
    @Volatile var last: Result? = null

    fun start(c: Context, l: Listener): Runner? {
        if (running != null) return null
        return Runner(c.applicationContext, l).also { running = it; it.start() }
    }

    class Runner(private val c: Context, @Volatile var listener: Listener) : Thread("fastcharge") {
        @Volatile var stopRequested = false
        private var dmesgStart: List<String> = emptyList()
        val samples = ArrayList<Sample>()
        var root = false
        var phase = "starting"
        private val t0 = SystemClock.elapsedRealtime()
        private val wall0 = System.currentTimeMillis()

        override fun run() {
            try {
                root = try { Priv.execProcess(listOf("su", "-c", "id"), 15_000)?.contains("uid=0") == true } catch (_: Throwable) { false }
                if (root) {
                    // Read identifiers only to strip them from dmesg/logcat text; never stored.
                    su("getprop ro.serialno; cat $PS/bms/soh_sn 2>/dev/null")?.lines()?.forEach { Redact.addSecret(it) }
                    // Snapshot before our polling adds read echoes to the ring buffer.
                    dmesgStart = su("dmesg | tail -n 30000", 20_000).orEmpty().lines()
                }
                var plugAt = -1L
                var nextAt = 0L
                while (!stopRequested) {
                    nextAt += INTERVAL_MS
                    val s = sample()
                    synchronized(samples) { samples += s }
                    val now = SystemClock.elapsedRealtime() - t0
                    if (plugAt < 0 && s.isPlugged) plugAt = now
                    phase = when {
                        plugAt >= 0 -> "recording"
                        else -> "waiting for charger"
                    }
                    listener.onSample(s, phase)
                    if (plugAt >= 0 && now - plugAt >= RUN_MS) break
                    if (plugAt < 0 && now >= WAIT_PLUG_MS) break
                    // Fixed cadence (t0 + k·2 s); if a sample ran late, skip ahead instead of bunching up.
                    var wait = nextAt - (SystemClock.elapsedRealtime() - t0)
                    while (wait < 0) { nextAt += INTERVAL_MS; wait += INTERVAL_MS }
                    try { sleep(wait) } catch (_: InterruptedException) {}
                }
                phase = "reading logs"
                listener.onSample(samples.last(), phase)
                val r = finish(if (stopRequested) "stopped by user" else if (plugAt < 0) "no charger within ${WAIT_PLUG_MS / 1000} s" else "60 s after plug-in")
                last = r
                listener.onDone(r)
            } catch (t: Throwable) {
                android.util.Log.e("hwtest", "fastcharge failed", t)
                val err = Redact.text(t.toString() + " @ " + t.stackTrace.take(4).joinToString(" < "))
                val txt = "HW Test — fast charge check\nVERDICT: ERROR\nFast charge check failed: $err\n"
                val r = Result(txt, JSONObject().put("error", err), write(c, JSONObject().put("error", err), txt), "Error")
                last = r
                listener.onDone(r)
            } finally {
                running = null
            }
        }

        private fun su(cmd: String, timeoutMs: Long = 15_000): String? =
            if (!root) null else try { Priv.execProcess(listOf("su", "-c", cmd), timeoutMs, 4 shl 20) } catch (_: Throwable) { null }

        private fun sample(nodes: Map<String, String> = POLLED): Sample = Sample(
            t = SystemClock.elapsedRealtime() - t0, v = readNodes(nodes), plugged = 0, bmStatus = 0, maxUa = 0, maxUv = 0,
            bmCurUa = 0, bmCc = 0, bmMv = 0, bmLevel = 0,
        ).let { s -> withBattery(s) }

        private fun readNodes(nodes: Map<String, String>): Map<String, String> {
            val v = LinkedHashMap<String, String>()
            if (root) {
                val out = su("grep -sH '' ${nodes.values.joinToString(" ")} 2>/dev/null", 8_000).orEmpty()
                val byPath = nodes.entries.associate { it.value to it.key }
                for (line in out.lines()) {
                    val i = line.indexOf(':'); if (i <= 0) continue
                    val k = byPath[line.substring(0, i)] ?: continue
                    val value = line.substring(i + 1)
                    v[k] = if (v.containsKey(k)) v[k] + " " + value else value
                }
            } else {
                for ((k, p) in nodes) try { File(p).takeIf { it.canRead() }?.readText()?.trim()?.let { v[k] = it } } catch (_: Throwable) {}
            }
            return v
        }

        private fun withBattery(s: Sample): Sample {
            val bi = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val bm = c.getSystemService(BatteryManager::class.java)
            fun prop(id: Int) = try { bm.getLongProperty(id) } catch (_: Throwable) { Long.MIN_VALUE }
            return Sample(
                t = s.t, v = s.v,
                plugged = bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0,
                bmStatus = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, 0) ?: 0,
                maxUa = bi?.getIntExtra("max_charging_current", -1) ?: -1,
                maxUv = bi?.getIntExtra("max_charging_voltage", -1) ?: -1,
                bmCurUa = prop(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
                bmCc = prop(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
                bmMv = bi?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1,
                bmLevel = bi?.let { it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / it.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1) } ?: -1,
            )
        }

        private fun finish(stopReason: String): Result {
            val svc = LinkedHashMap<String, String>()
            if (root) {
                val out = su(SERVICES.joinToString("; ") { "echo \"$it=\$(getprop init.svc.$it)\"" }).orEmpty()
                for (l in out.lines()) { val i = l.indexOf('='); if (i > 0) svc[l.substring(0, i)] = l.substring(i + 1).ifEmpty { "(not defined)" } }
            } else for (s in SERVICES) svc[s] = Priv.getprop("init.svc.$s").ifEmpty { "(unreadable)" }

            val dumpsys = (su("dumpsys battery") ?: try {
                Priv.execProcess(listOf("dumpsys", "battery"), 10_000)?.takeUnless { it.contains("Permission Denial") }
            } catch (_: Throwable) { null }).orEmpty()
            // Filtered here, not with grep: the charger driver echoes every sysfs read as "<node>_get <value>",
            // so our own 2 s polling would otherwise push the real events out of the last 200 lines.
            val dm = LinkedHashSet<String>().apply { addAll(dmesgStart); addAll(su("dmesg | tail -n 30000", 20_000).orEmpty().lines()) }.toList()
            val getter = Regex("""^\[\s*[\d.]+\]\s+(\w+_get\s+-?\d+\s*$|\[SC8541_\w+\]\s+sc8541_(get_adc_data|check_charge_enabled))""")
            val pat = Regex("""CHARGE_LOOP|pd_authentication|authentic|verify|batterysecret|pd_cp|apdo|\bpps\b|\bPPS\b|XMCHG_PDM|sc8541""")
            val hits = dm.filter { pat.containsMatchIn(it) }
            val dmesgLoop = hits.filter { it.contains("CHARGE_LOOP") }.takeLast(30).joinToString("\n")
            val getters = hits.count { getter.containsMatchIn(it) }
            val dmesgOther = hits.filter { !it.contains("CHARGE_LOOP") && !getter.containsMatchIn(it) }.takeLast(200).joinToString("\n")
            val authGet = getters.toString()
            val avc = su("{ dmesg; logcat -d -b all; } 2>/dev/null | grep 'avc:' | grep -E 'batt|charg|power_supply|pd' | tail -60").orEmpty()
            val daemons = su("logcat -d -b all 2>/dev/null | grep -iE 'batterysecret|micharge|charge_logger|batteryantiaging' | tail -60").orEmpty()

            val snap = synchronized(samples) { ArrayList(samples) }
            val o = analyse(snap, svc, stopReason)
            val once = readNodes(NODES.filterKeys { it in ONCE })
            o.put("read_once", JSONObject(once.mapValues { Redact.text(it.value) } as Map<*, *>))
            o.put("dumpsys_battery", cleanLines(dumpsys))
            o.put("dmesg", cleanLines(dmesgOther))
            o.put("dmesg_charge_loop", cleanLines(dmesgLoop))
            o.put("dmesg_getter_lines", authGet.toIntOrNull() ?: -1)
            o.put("avc", cleanLines(avc))
            o.put("logcat_charger_daemons", cleanLines(daemons))
            val txt = toText(o)
            return Result(txt, o, write(c, o, txt), o.optJSONObject("verdict")?.optString("title").orEmpty())
        }

        private fun analyse(ss: List<Sample>, svc: Map<String, String>, stopReason: String): JSONObject {
            val o = JSONObject()
            o.put("schema", 1); o.put("app", "hwtest-fastcharge")
            o.put("device", JSONObject().apply {
                put("manufacturer", Build.MANUFACTURER); put("model", Build.MODEL); put("device", Build.DEVICE)
                put("android", Build.VERSION.RELEASE); put("build_display", Build.DISPLAY); put("incremental", Build.VERSION.INCREMENTAL)
                put("rom", listOf("ro.crdroid.build.version", "ro.lineage.build.version", "ro.mi.os.version.name")
                    .mapNotNull { k -> Priv.getprop(k).takeIf { it.isNotEmpty() }?.let { "${k.removePrefix("ro.")}=$it" } }.joinToString(" "))
                put("kernel", System.getProperty("os.version"))
            })
            o.put("started", Report.iso(wall0)); o.put("duration_s", (SystemClock.elapsedRealtime() - t0) / 1000)
            o.put("stop_reason", stopReason)
            o.put("privilege", if (root) "root" else "none (app only: most nodes unreadable)")
            o.put("sysfs_readable", ss.lastOrNull()?.v?.size ?: 0)
            o.put("services", JSONObject(svc as Map<*, *>))

            val pl = ss.filter { it.isPlugged }
            // Sign of bms/current_now while charging: decided from the samples, never assumed.
            val charging = pl.filter { it.s("battery/status").equals("Charging", true) || it.bmStatus == BatteryManager.BATTERY_STATUS_CHARGING }
            val neg = charging.count { (it.batUa ?: 0) < 0 }; val pos = charging.count { (it.batUa ?: 0) > 0 }
            val sign = if (neg > pos) -1 else 1
            val ccDelta = if (pl.size >= 2 && pl.first().bmCc > 0 && pl.last().bmCc > 0) pl.last().bmCc - pl.first().bmCc else null
            o.put("current_sign", JSONObject().apply {
                put("charging_is", if (sign < 0) "negative" else "positive")
                put("samples_charging", charging.size); put("negative", neg); put("positive", pos)
                if (ccDelta != null) put("charge_counter_delta_uah", ccDelta)
                put("note", if (charging.isEmpty()) "no samples with status Charging; sign not verified" else
                    "bms/current_now is ${if (sign < 0) "negative" else "positive"} in ${maxOf(neg, pos)}/${charging.size} charging samples" +
                        (ccDelta?.let { ", charge counter ${if (it >= 0) "+" else ""}${it / 1000} mAh over the run" } ?: ""))
            })
            fun chgMa(s: Sample) = s.batUa?.let { it * sign / 1000.0 }
            fun batW(s: Sample): Double? { val i = s.batUa ?: return null; val v = s.batUv ?: return null; return i * sign * v / 1e12 }

            val bw = pl.mapNotNull { batW(it) }
            val iw = pl.mapNotNull { it.inW }
            val fw = pl.map { it.fwW }
            fun med(x: List<Double>) = if (x.isEmpty()) null else x.sorted()[x.size / 2]
            val authAny = pl.any { it.auth }; val pumpAny = pl.any { it.pump }
            val fastSamples = pl.filter { it.auth && it.pump }
            val pdAny = pl.any { it.pdSeen }
            val last = pl.lastOrNull() ?: ss.lastOrNull()
            val types = pl.map { it.s("usb/real_type") }.filter { it.isNotEmpty() }.distinct()
            val peakBat = bw.maxOrNull() ?: 0.0
            val peakFw = fw.maxOrNull() ?: 0.0
            val soc = last?.i("battery/capacity") ?: last?.bmLevel ?: -1

            val (code, title) = when {
                !root && (ss.lastOrNull()?.v?.size ?: 0) < 5 -> "no_root" to "Root needed"
                pl.isEmpty() -> "not_plugged" to "No charger connected"
                fastSamples.isNotEmpty() -> "fast" to "Fast charge active"
                pumpAny && !authAny -> "pump_unverified" to "Charge pump active, adapter not Xiaomi-verified"
                authAny && !pumpAny -> "verified_no_pump" to "Adapter verified, charge pump off"
                pdAny && !authAny -> "not_verified" to "Xiaomi adapter not verified"
                else -> "plain" to "Plain charger / cable limit"
            }
            val why = ArrayList<String>()
            when (code) {
                "no_root" -> why += "Grant HW Test superuser access in KernelSU / Magisk and run again; without root the charger nodes cannot be read."
                "not_plugged" -> why += "No sample saw a charger. Plug the charger in within ${WAIT_PLUG_MS / 1000} s after tapping Start."
                "fast" -> why += "pd_authentication=1 and cp_master/online=1 in ${fastSamples.size}/${pl.size} samples; battery peak ${f1(peakBat)} W."
                "pump_unverified" -> why += "cp_master/online=1 without pd_authentication=1 (a PD/PPS charger that is not a verified Xiaomi adapter); battery peak ${f1(peakBat)} W."
                "verified_no_pump" -> why += "pd_authentication=1, but the charge pump (cp_master) never came online."
                "not_verified" -> why += "PD seen (real_type ${types.joinToString("/")}${pdHint(pl)}), but pd_authentication stayed 0" +
                    " (pd_verifying=${last?.s("usb/pd_verifying")}, pd_verify_done=${last?.s("usb/pd_verify_done")}, usbpd_verifed=${last?.s("pd_adapter/usbpd_verifed")})."
                else -> why += "No PD contract and no Xiaomi verification seen (real_type ${types.joinToString("/").ifEmpty { "?" }}); " +
                    "the charger, cable or port does not offer PD/PPS. Battery peak ${f1(peakBat)} W."
            }
            if (code != "fast" && code != "pump_unverified" && code != "no_root" && code != "not_plugged") {
                if (soc >= 85) why += "Battery is at $soc %: fast charge tapers or stops near full. Run again below 80 %."
                if (pl.any { it.i("battery/input_suspend") == 1 }) why += "battery/input_suspend=1 during the run (input suspended)."
                val tdie = pl.mapNotNull { it.l("cp_master/cp_tdie") }.maxOrNull()
                val tcon = pl.mapNotNull { it.l("usb/connector_temp") }.maxOrNull()
                if (tdie != null && tdie >= 80) why += "Charge pump die temperature reached $tdie °C."
                if (tcon != null && tcon >= 500) why += "Connector temperature reached ${tcon / 10.0} °C."
            }
            if (code == "fast" && soc >= 0) why += "Battery at $soc %."
            val fwLabel = fwLabel(peakFw)
            val lsNote = if (pl.isNotEmpty()) "Lockscreen label (framework): Max charging current ${(pl.maxOf { it.maxUa }) / 1000} mA × " +
                "Max charging voltage ${f2(pl.maxOf { it.maxUv } / 1e6)} V = ${f1(peakFw)} W → \"$fwLabel\" (AOSP defaults: < 5 W slowly, > 7.5 W rapidly). " +
                "Real: battery ${f1(peakBat)} W, input ${f1(iw.maxOrNull() ?: 0.0)} W." +
                (if (last?.s("usb/voltage_max") == "1") " usb/voltage_max reads 1, so the framework uses the battery voltage and the label can say slow while the pump runs." else "")
                else ""
            if (lsNote.isNotEmpty()) why += lsNote
            o.put("verdict", JSONObject().apply { put("code", code); put("title", title); put("why", JSONArray(why)) })

            o.put("summary", JSONObject().apply {
                put("samples", ss.size); put("samples_plugged", pl.size)
                put("real_type", JSONArray(types)); put("pd_type", JSONArray(pl.map { it.s("usb/pd_type") }.distinct()))
                put("pd_seen", pdAny); put("pd_authentication_seen", authAny); put("charge_pump_seen", pumpAny)
                put("charge_pump_slave_seen", pl.any { it.pumpSlave })
                put("battery_w_peak", r2(peakBat)); put("battery_w_median", r2(med(bw) ?: 0.0))
                put("charge_ma_peak", (pl.mapNotNull { chgMa(it) }.maxOrNull() ?: 0.0).roundToInt())
                put("input_w_peak", r2(iw.maxOrNull() ?: 0.0)); put("input_w_median", r2(med(iw) ?: 0.0))
                put("framework_w_peak", r2(peakFw)); put("framework_label", fwLabel)
                put("framework_max_charging_current_ua", pl.maxOfOrNull { it.maxUa } ?: -1)
                put("framework_max_charging_voltage_uv", pl.maxOfOrNull { it.maxUv } ?: -1)
                put("soc_start", pl.firstOrNull()?.bmLevel ?: -1); put("soc_end", soc)
            })
            o.put("samples", JSONArray().apply {
                for (s in ss) put(JSONObject().apply {
                    put("t", s.t / 1000.0); put("plugged", s.plugged); put("bm_status", s.bmStatus)
                    put("fw_max_ua", s.maxUa); put("fw_max_uv", s.maxUv)
                    batW(s)?.let { put("bat_w", r2(it)) }; s.inW?.let { put("in_w", r2(it)) }
                    put("v", JSONObject(s.v.mapValues { Redact.text(it.value) } as Map<*, *>))
                })
            })
            return o
        }
    }

    private fun pdHint(pl: List<Sample>): String {
        val l = pl.lastOrNull { it.pdSeen } ?: return ""
        return ", pd_adapter ${l.s("pd_adapter/current_state")}, apdo_max ${l.s("usb/apdo_max")}"
    }

    fun fwLabel(w: Double) = when { w <= 0 -> "unknown"; w < 5 -> "charging slowly"; w > 7.5 -> "charging rapidly"; else -> "charging" }

    private fun cleanLines(s: String): JSONArray = JSONArray().apply {
        for (l in s.lines()) {
            if (l.isBlank()) continue
            if (Regex("(?i)soh_sn|serial|\\bsn\\s*[=:]").containsMatchIn(l)) continue
            put(Redact.text(l.trimEnd()))
        }
    }

    fun f1(d: Double) = String.format(Locale.ROOT, "%.1f", d)
    fun f2(d: Double) = String.format(Locale.ROOT, "%.2f", d)
    private fun r2(d: Double) = (d * 100).roundToInt() / 100.0

    /** One live line for the screen. */
    fun live(s: Sample, sign: Int): String {
        val ua = s.batUa; val uv = s.batUv
        val ma = ua?.let { abs(it) / 1000 }
        val dir = when { ua == null -> ""; (ua * sign) > 0 -> "+"; ua == 0L -> ""; else -> "−" }
        val w = if (ua != null && uv != null) abs(ua) * uv / 1e12 else null
        return buildString {
            append(s.s("usb/real_type").ifEmpty { if (s.isPlugged) "plugged" else "unplugged" })
            append(" · auth ").append(s.s("usb/pd_authentication").ifEmpty { "?" })
            append(" · pump ").append(if (s.pump) (if (s.pumpSlave) "on×2" else "on") else "off")
            append(" · ").append(ma?.let { "$dir$it mA" } ?: "? mA")
            append(" · ").append(uv?.let { f2(it / 1e6) + " V" } ?: "? V")
            append(" · ").append(w?.let { f1(it) + " W" } ?: "? W")
            s.inW?.let { append(" (in ").append(f1(it)).append(" W)") }
        }
    }

    fun toText(o: JSONObject): String {
        val sb = StringBuilder()
        val v = o.optJSONObject("verdict") ?: JSONObject()
        val d = o.optJSONObject("device") ?: JSONObject()
        sb.appendLine("HW Test — fast charge check")
        sb.appendLine("${d.optString("manufacturer")} ${d.optString("model")} (${d.optString("device")}), Android ${d.optString("android")}, ${d.optString("build_display")}")
        d.optString("rom").takeIf { it.isNotEmpty() }?.let { sb.appendLine("ROM: $it") }
        sb.appendLine("Kernel: ${d.optString("kernel")}")
        sb.appendLine("Started ${o.optString("started")}, ${o.optLong("duration_s")} s, ${o.optString("stop_reason")}, privilege ${o.optString("privilege")}")
        if (o.has("error")) { sb.appendLine("ERROR: ${o.optString("error")}"); return sb.toString() }
        sb.appendLine()
        sb.appendLine("VERDICT: ${v.optString("title").uppercase(Locale.ROOT)}")
        v.optJSONArray("why")?.let { for (i in 0 until it.length()) sb.appendLine("  - ${it.optString(i)}") }
        sb.appendLine()
        val s = o.optJSONObject("summary") ?: JSONObject()
        sb.appendLine("SUMMARY")
        sb.appendLine("  real_type ${s.optJSONArray("real_type")}  pd_type ${s.optJSONArray("pd_type")}  PD seen ${s.optBoolean("pd_seen")}  " +
            "auth seen ${s.optBoolean("pd_authentication_seen")}  pump seen ${s.optBoolean("charge_pump_seen")} (slave ${s.optBoolean("charge_pump_slave_seen")})")
        sb.appendLine("  battery  peak ${s.optDouble("battery_w_peak")} W, median ${s.optDouble("battery_w_median")} W, peak ${s.optInt("charge_ma_peak")} mA")
        sb.appendLine("  input    peak ${s.optDouble("input_w_peak")} W, median ${s.optDouble("input_w_median")} W")
        sb.appendLine("  framework ${s.optDouble("framework_w_peak")} W (${s.optString("framework_label")}): max_charging_current " +
            "${s.optLong("framework_max_charging_current_ua")} uA, max_charging_voltage ${s.optLong("framework_max_charging_voltage_uv")} uV")
        sb.appendLine("  battery level ${s.optInt("soc_start")} % → ${s.optInt("soc_end")} %, samples ${s.optInt("samples_plugged")}/${s.optInt("samples")} plugged")
        sb.appendLine("  current sign: ${o.optJSONObject("current_sign")?.optString("note")}")
        sb.appendLine()
        sb.appendLine("SERVICES")
        o.optJSONObject("services")?.let { j -> for (k in j.keys()) sb.appendLine("  init.svc.$k = ${j.optString(k)}") }
        sb.appendLine()

        val arr = o.optJSONArray("samples") ?: JSONArray()
        sb.appendLine("TIMELINE (every ${INTERVAL_MS / 1000} s)")
        val cols = listOf("t" to 5, "type" to 8, "pdt" to 3, "aut" to 3, "vfy" to 3, "cp" to 3, "vbus" to 5, "ibus" to 5, "cpV" to 5, "cpI" to 5,
            "batmA" to 6, "batV" to 5, "batW" to 5, "inW" to 5, "fwW" to 5, "icl" to 5, "tCon" to 4, "tCp" to 3, "soc" to 3, "status" to 11)
        sb.appendLine(cols.joinToString(" ") { (n, w) -> n.padStart(w) })
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i); val x = j.optJSONObject("v") ?: JSONObject()
            fun g(k: String) = x.optString(k, "-").ifEmpty { "-" }
            val ma = x.optString("bms/current_now").toLongOrNull()?.let { (it / 1000).toString() } ?: "-"
            val bv = x.optString("bms/voltage_now").toLongOrNull()?.let { f2(it / 1e6) } ?: "-"
            val icl = x.optString("mtk-master-charger/input_current_limit").toLongOrNull()?.let { (it / 1000).toString() } ?: "-"
            val tcon = x.optString("usb/connector_temp").toLongOrNull()?.let { (it / 10).toString() } ?: "-"
            val fwW = if (j.optInt("fw_max_ua") > 0) f1((j.optInt("fw_max_ua") / 1000.0) * ((if (j.optInt("fw_max_uv") <= 0) 5_000_000 else j.optInt("fw_max_uv")) / 1000.0) / 1e6) else "-"
            val cp = when { g("cp_master/online") == "1" && g("cp_slave/online") == "1" -> "2"; g("cp_master/online") == "1" -> "1"; else -> "0" }
            val vals = listOf(f1(j.optDouble("t")), g("usb/real_type").take(8), g("usb/pd_type"), g("usb/pd_authentication"), g("usb/pd_verifying"), cp,
                g("usb/voltage_now"), g("usb/input_current_now"), g("cp_master/cp_vbus"), g("cp_master/cp_ibus"), ma, bv,
                if (j.has("bat_w")) f1(j.optDouble("bat_w")) else "-", if (j.has("in_w")) f1(j.optDouble("in_w")) else "-", fwW, icl, tcon,
                g("cp_master/cp_tdie"), g("battery/capacity"), (if (j.optInt("plugged") == 0) "unplugged" else g("battery/status")).take(11))
            sb.appendLine(cols.zip(vals).joinToString(" ") { (c, v) -> v.padStart(c.second) })
        }
        sb.appendLine("  vbus/ibus = usb/voltage_now (mV) / input_current_now (mA); cpV/cpI = cp_master cp_vbus/cp_ibus; batmA raw bms/current_now")
        sb.appendLine("  (sign as read), batW = battery power (charging positive), inW = input power, fwW = framework max current × voltage,")
        sb.appendLine("  icl = mtk-master-charger/input_current_limit (mA), tCon = connector °C, tCp = cp_tdie °C.")
        sb.appendLine()

        // Full raw values: first plugged sample, the peak sample and the last sample.
        var peakIdx = -1; var peak = -1.0; var firstPl = -1
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i)
            if (j.optInt("plugged") != 0 && firstPl < 0) firstPl = i
            if (j.optDouble("bat_w", -1.0) > peak) { peak = j.optDouble("bat_w"); peakIdx = i }
        }
        val picks = linkedMapOf<String, Int>()
        if (firstPl >= 0) picks["first plugged"] = firstPl
        if (peakIdx >= 0) picks["peak battery W"] = peakIdx
        if (arr.length() > 0) picks["last"] = arr.length() - 1
        for ((name, idx) in picks) {
            val j = arr.optJSONObject(idx); val x = j.optJSONObject("v") ?: JSONObject()
            sb.appendLine("RAW VALUES — $name (t=${j.optDouble("t")} s)")
            for (k in NODES.keys) if (k !in ONCE) sb.appendLine("  ${k.padEnd(44)} ${x.optString(k, "(missing)")}")
            sb.appendLine()
        }
        o.optJSONObject("read_once")?.let { j ->
            sb.appendLine("READ ONCE AT THE END (slow PD queries)")
            for (k in ONCE) sb.appendLine("  ${k.padEnd(44)} ${j.optString(k, "(missing)")}")
            sb.appendLine()
        }

        fun section(title: String, key: String) {
            val a = o.optJSONArray(key) ?: JSONArray()
            sb.appendLine("$title (${a.length()} lines)")
            for (i in 0 until a.length()) sb.appendLine("  ${a.optString(i)}")
            sb.appendLine()
        }
        section("DUMPSYS BATTERY", "dumpsys_battery")
        section("DMESG (charger / PD / verify, last 200; CHARGE_LOOP below; ${o.optInt("dmesg_getter_lines")} '<node>_get <value>' read echoes left out)", "dmesg")
        section("DMESG CHARGE_LOOP (last 30)", "dmesg_charge_loop")
        section("AVC DENIALS (batt|charg|power_supply|pd)", "avc")
        section("LOGCAT (charger daemons, last 60)", "logcat_charger_daemons")
        return sb.toString()
    }

    internal fun write(c: Context, o: JSONObject, txt: String): File? {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val js = o.toString(2)
        var main: File? = null
        for (dir in listOf(Report.publicDir(), File(c.filesDir, "fastcharge"))) {
            try {
                dir.mkdirs()
                val f = File(dir, "fastcharge-$stamp.txt")
                f.writeText(txt)
                File(dir, "fastcharge-$stamp.json").writeText(js)
                for ((n, body) in listOf("fastcharge-latest.txt" to txt, "fastcharge-latest.json" to js)) {
                    try { File(dir, n).apply { if (exists() && !canWrite()) delete() }.writeText(body) } catch (_: Throwable) {}
                }
                if (main == null) main = f
            } catch (_: Throwable) {}
        }
        return main
    }

    fun latestText(c: Context): String? =
        listOf(File(Report.publicDir(), "fastcharge-latest.txt"), File(c.filesDir, "fastcharge/fastcharge-latest.txt"))
            .firstOrNull { it.canRead() }?.readText()
}
