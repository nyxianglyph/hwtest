package dev.nyxian.hwtest.batlog

import android.content.Context
import android.os.Build
import dev.nyxian.hwtest.Priv
import dev.nyxian.hwtest.Redact
import dev.nyxian.hwtest.Report
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Turns the recorded samples plus one `dumpsys batterystats -c` (checkin format) into the battery log report.
 *
 * Attribution is by time and counts, never by batterystats' mAh estimates: without a power_profile.xml those
 * are meaningless. Drain (mAh) comes from the fuel gauge charge counter only.
 *
 * Checkin lines used (`9,<uid>,l,<type>,...`, AOSP BatteryStats.dumpCheckin):
 *   bt  battery realtime/uptime (awake time), screen-off realtime/uptime
 *   dc  discharge mAh total / screen off / screen doze / light doze / deep doze
 *   m   screen on, mobile radio active time and count, doze times
 *   sgt signal strength bin times, sst scanning time, dct time per data RAT
 *   awl per-uid aggregated partial wake lock time; wl per-tag wake locks
 *   wua per-uid alarm wake-ups; nt per-uid network bytes, mobile radio time, radio wake-ups
 *   cpu per-uid CPU; sr per-uid sensor time (-10000 = GPS); st per-uid process state times; jb jobs
 *   kwl kernel wake locks; wr kernel wakeup reasons
 *   h   compact history (charge Bcc, screen S/Sd, mobile radio Pr, Pcn, Pss, Pst, Wsp, running r, wr=)
 */
object BatAnalysis {

    // ------------------------------------------------------------------ model

    private class App(val uid: Int) {
        var awlMs = 0L; var wlSumMs = 0L; var alarms = 0L; var radioWakeups = 0L; var mobileRadioMs = 0L
        var mobileBytes = 0L; var wifiBytes = 0L; var cpuMs = 0L; var gpsMs = 0L; var sensorMs = 0L
        var fgsMs = 0L; var topMs = 0L; var jobMs = 0L; var jobs = 0L
        val wlTags = HashMap<String, Long>()
        val alarmTags = HashMap<String, Long>()
        val wakelockMs get() = if (awlMs > 0) awlMs else wlSumMs
        val wakeups get() = alarms + radioWakeups
    }

    private class Pt(val t: Long, val mah: Double, val lvl: Int)
    private class Seg(val t0: Long, val t1: Long, val s: HState)

    /** History state at one moment. */
    private data class HState(
        var screen: String = "off", var wifiConn: Boolean = false, var pst: String = "in",
        var running: Boolean = false, var radio: Boolean = false, var rat: String = "none", var sig: String = "0",
        var plugged: Boolean = false, var idle: String = "off",
    ) {
        val conn get() = when { wifiConn -> "wifi"; pst == "off" -> "radio_off"; else -> "cellular" }
        val key get() = "$screen|$conn"
    }

    private class Checkin {
        val apps = HashMap<Int, App>()
        val uidPkgs = HashMap<Int, MutableList<String>>()
        val hsp = HashMap<Int, Pair<Int, String>>()
        val kwl = ArrayList<Triple<String, Long, Long>>()
        val wr = ArrayList<Triple<String, Long, Long>>()
        var bt: List<Long> = emptyList(); var dc: List<Long> = emptyList(); var m: List<Long> = emptyList()
        var sgt: List<Long> = emptyList(); var dct: List<Long> = emptyList(); var sst: List<Long> = emptyList()
        var capacity = 0L
        val hist = ArrayList<List<String>>()
        fun app(uid: Int) = apps.getOrPut(uid) { App(uid) }
    }

    private val RAT_NAMES = listOf(
        "none", "gprs", "edge", "umts", "cdma", "evdo_0", "evdo_A", "1xrtt", "hsdpa", "hsupa", "hspa", "iden", "evdo_b",
        "lte", "ehrpd", "hspap", "gsm", "td_scdma", "iwlan", "lte_ca", "nr", "emngcy", "other",
    )
    private val SIG_NAMES = listOf("none", "poor", "moderate", "good", "great")

    // ------------------------------------------------------------------ parsing

    private fun csv(line: String): List<String> {
        val out = ArrayList<String>(16)
        val sb = StringBuilder()
        var q = false
        for (ch in line) {
            when {
                ch == '"' -> q = !q
                ch == ',' && !q -> { out += sb.toString(); sb.setLength(0) }
                else -> sb.append(ch)
            }
        }
        out += sb.toString()
        return out
    }

    private fun List<String>.l(i: Int): Long = getOrNull(i)?.toLongOrNull() ?: 0L

    private fun parseCheckin(text: String): Checkin {
        val ck = Checkin()
        for (line in text.lineSequence()) {
            if (!line.startsWith("9,")) continue
            val f = csv(line.trimEnd())
            if (f.size < 3) continue
            when (f[1]) {
                "h" -> { ck.hist += f; continue }
                "hsp" -> { f.getOrNull(2)?.toIntOrNull()?.let { ck.hsp[it] = (f.getOrNull(3)?.toIntOrNull() ?: -1) to f.getOrNull(4).orEmpty() }; continue }
            }
            val uid = f[1].toIntOrNull() ?: continue
            if (f[2] == "i") {
                if (f.getOrNull(3) == "uid" && f.size >= 6) f[4].toIntOrNull()?.let { ck.uidPkgs.getOrPut(it) { ArrayList() } += f[5] }
                continue
            }
            if (f[2] != "l" || f.size < 4) continue
            val v = f.subList(4, f.size)
            when (f[3]) {
                "bt" -> ck.bt = v.map { it.toLongOrNull() ?: 0 }
                "dc" -> ck.dc = v.map { it.toLongOrNull() ?: 0 }
                "m" -> ck.m = v.map { it.toLongOrNull() ?: 0 }
                "sgt" -> ck.sgt = v.map { it.toLongOrNull() ?: 0 }
                "dct" -> ck.dct = v.map { it.toLongOrNull() ?: 0 }
                "sst" -> ck.sst = v.map { it.toLongOrNull() ?: 0 }
                "pws" -> ck.capacity = v.l(0)
                "kwl" -> if (v.isNotEmpty() && v[0].isNotEmpty()) ck.kwl += Triple(v[0], v.l(1), v.l(2))
                "wr" -> if (v.isNotEmpty()) ck.wr += Triple(v[0], v.l(1), v.l(2))
                "awl" -> ck.app(uid).awlMs += v.l(0)
                "wl" -> {
                    val p = v.indexOf("p")
                    if (p > 0) {
                        val ms = v.l(p - 1)
                        val a = ck.app(uid)
                        a.wlSumMs += ms
                        if (ms > 0) a.wlTags.merge(v[0], ms, Long::plus)
                    }
                }
                "wua" -> if (v.size >= 2) {
                    val n = v.l(v.size - 1)
                    val a = ck.app(uid)
                    a.alarms += n
                    a.alarmTags.merge(v.subList(0, v.size - 1).joinToString(","), n, Long::plus)
                }
                "nt" -> {
                    val a = ck.app(uid)
                    a.mobileBytes += v.l(0) + v.l(1)
                    a.wifiBytes += v.l(2) + v.l(3)
                    a.mobileRadioMs += v.l(8)
                    a.radioWakeups += v.l(12) + v.l(13)
                }
                "cpu" -> ck.app(uid).cpuMs += v.l(0) + v.l(1)
                "sr" -> {
                    val a = ck.app(uid)
                    if (v.getOrNull(0) == "-10000") a.gpsMs += v.l(1) else a.sensorMs += v.l(1)
                }
                "st" -> { val a = ck.app(uid); a.topMs += v.l(0); a.fgsMs += v.l(1) }
                "jb" -> if (v.size >= 3) { val a = ck.app(uid); a.jobMs += v.l(1); a.jobs += v.l(2) }
            }
        }
        return ck
    }

    /** History → state segments (wall clock), charge points, wake reason counts, CPU wake-ups. */
    private class HistOut {
        val segs = ArrayList<Seg>()
        val pts = ArrayList<Pt>()
        val wakeReasons = HashMap<String, Long>()
        val wakeupTimes = ArrayList<Long>()
    }

    private fun parseHistory(ck: Checkin): HistOut {
        val out = HistOut()
        var t = 0L
        var wallBase = -1L
        var tBase = 0L
        var st = HState()
        var lvl = -1
        var lastWall = -1L
        for (f in ck.hist) {
            val head = f.getOrNull(2) ?: continue
            val delta = head.substringBefore(':').toLongOrNull() ?: 0L
            t += delta
            if (head.contains("TIME:")) {
                head.substringAfterLast("TIME:").toLongOrNull()?.let { wallBase = it; tBase = t }
            }
            if (wallBase < 0) continue
            val wall = wallBase + (t - tBase)
            if (lastWall >= 0 && wall > lastWall) out.segs += Seg(lastWall, wall, st.copy())
            lastWall = wall
            val wasRunning = st.running
            for (i in 3 until f.size) {
                val tok = f[i]
                if (tok.isEmpty()) continue
                val sign = tok[0]
                val body = if (sign == '+' || sign == '-') tok.substring(1) else tok
                val k = body.substringBefore('=')
                val value = if (body.contains('=')) body.substringAfter('=') else null
                val on = sign != '-'
                when (k) {
                    "Bl" -> lvl = value?.toIntOrNull() ?: lvl
                    "Bcc" -> value?.toDoubleOrNull()?.let { out.pts += Pt(wall, it, lvl) }
                    "BP" -> st.plugged = on
                    "Bp" -> st.plugged = value != "n"
                    "S" -> st.screen = if (on) "on" else if (st.screen == "on") "off" else st.screen
                    "Sd" -> st.screen = if (on) "doze" else if (st.screen == "doze") "off" else st.screen
                    "r" -> st.running = on
                    "Pr" -> st.radio = on
                    "Pcn" -> st.rat = value ?: st.rat
                    "Pss" -> st.sig = value ?: st.sig
                    "Pst" -> st.pst = value ?: st.pst
                    "Wsp" -> st.wifiConn = value == "compl"
                    "W" -> if (!on) st.wifiConn = false
                    "di" -> st.idle = value ?: st.idle
                    "wr" -> value?.toIntOrNull()?.let { idx ->
                        val name = ck.hsp[idx]?.second ?: "#$idx"
                        out.wakeReasons.merge(name, 1L, Long::plus)
                    }
                }
            }
            if (!wasRunning && st.running) out.wakeupTimes += wall
            if (out.pts.isNotEmpty() && out.pts.last().lvl < 0 && lvl >= 0) {
                val p = out.pts.removeAt(out.pts.size - 1); out.pts += Pt(p.t, p.mah, lvl)
            }
        }
        return out
    }

    // ------------------------------------------------------------------ helpers

    private fun clipSegs(segs: List<Seg>, a: Long, b: Long): List<Seg> =
        segs.mapNotNull { s -> val t0 = max(s.t0, a); val t1 = min(s.t1, b); if (t1 > t0) Seg(t0, t1, s.s) else null }

    /** Time per key of [segs] inside [a, b). segs must be sorted. */
    private fun overlap(segs: List<Seg>, a: Long, b: Long, key: (HState) -> String): Map<String, Long> {
        val m = HashMap<String, Long>()
        var lo = 0; var hi = segs.size
        while (lo < hi) { val mid = (lo + hi) / 2; if (segs[mid].t1 <= a) lo = mid + 1 else hi = mid }
        var i = lo
        while (i < segs.size && segs[i].t0 < b) {
            val s = segs[i]
            val d = min(s.t1, b) - max(s.t0, a)
            if (d > 0) m.merge(key(s.s), d, Long::plus)
            i++
        }
        return m
    }

    private fun interp(pts: List<Pt>, t: Long, f: (Pt) -> Double): Double {
        if (pts.isEmpty()) return Double.NaN
        if (t <= pts.first().t) return f(pts.first())
        if (t >= pts.last().t) return f(pts.last())
        var lo = 0; var hi = pts.size - 1
        while (hi - lo > 1) { val mid = (lo + hi) / 2; if (pts[mid].t <= t) lo = mid else hi = mid }
        val p0 = pts[lo]; val p1 = pts[hi]
        if (p1.t == p0.t) return f(p0)
        return f(p0) + (f(p1) - f(p0)) * (t - p0.t).toDouble() / (p1.t - p0.t)
    }

    fun dur(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 60 -> "$s s"
            s < 3600 -> "${s / 60} min"
            else -> "${s / 3600} h ${(s % 3600) / 60} min"
        }
    }

    private fun r1(d: Double) = if (d.isNaN() || d.isInfinite()) 0.0 else Math.round(d * 10.0) / 10.0
    private fun r2(d: Double) = if (d.isNaN() || d.isInfinite()) 0.0 else Math.round(d * 100.0) / 100.0
    private fun fmt(d: Double, n: Int = 1) = String.format(Locale.ROOT, "%.${n}f", d)
    private fun pct(a: Long, b: Long) = if (b > 0) r1(a * 100.0 / b) else 0.0

    private val SYSTEM_UIDS = mapOf(
        0 to "kernel/root", 1000 to "android system", 1001 to "phone (radio)", 1002 to "bluetooth", 1010 to "wifi",
        1013 to "media", 1017 to "keystore", 1040 to "mediaextractor", 1051 to "dns", 1058 to "tombstoned", 1067 to "incidentd", 1072 to "gpu_service", 1019 to "drm", 1021 to "gps", 1027 to "nfc", 1036 to "logd", 1041 to "audioserver",
        1046 to "mediacodec", 1047 to "cameraserver", 1053 to "webview_zygote", 1066 to "statsd", 1068 to "secure_element",
        1069 to "lmkd", 1073 to "network_stack", 1076 to "ext_data", 2000 to "shell", 9999 to "nobody",
    )

    private fun uidName(c: Context, ck: Checkin, uid: Int): String {
        val appId = uid % 100_000
        val user = uid / 100_000
        val suffix = if (user > 0) " (user $user)" else ""
        SYSTEM_UIDS[appId]?.let { return "$it (uid $appId)$suffix" }
        if (appId in 90_000..99_999) return "isolated process (uid $uid)"
        val pk = ck.uidPkgs[uid]?.distinct()
            ?: try { c.packageManager.getPackagesForUid(uid)?.toList() } catch (_: Throwable) { null }
        if (!pk.isNullOrEmpty()) {
            val s = pk.sorted()
            return Redact.text(if (s.size == 1) s[0] else "${s[0]} (+${s.size - 1} shared)") + suffix
        }
        val n = try { c.packageManager.getNameForUid(uid) } catch (_: Throwable) { null }
        return Redact.text(n ?: "uid $uid")
    }

    // ------------------------------------------------------------------ build

    fun build(
        c: Context, st: BatLog.State, samplesAll: List<JSONObject>, stopReason: String,
        checkin: String?, checkinHow: String, wsStart: String?, wsEnd: String?, suspend0: Long, suspend1: Long,
    ): JSONObject {
        val o = JSONObject()
        o.put("schema", 1)
        o.put("app", "hwtest-batlog")
        o.put("app_version", try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (_: Throwable) { "?" })
        o.put("device", JSONObject()
            .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL).put("device", Build.DEVICE)
            .put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT).put("build_display", Build.DISPLAY)
            .put("build_id", Build.ID).put("kernel", System.getProperty("os.version"))
            .put("rom", listOf("ro.crdroid.build.version", "ro.lineage.build.version").map { Priv.getprop(it) }.firstOrNull { it.isNotEmpty() } ?: ""))

        // Samples up to the first plugged one (the recording ends at plug-in).
        val samples = ArrayList<JSONObject>()
        for (s in samplesAll) { samples += s; if (s.optInt("plug", 0) != 0 && samples.size > 1) break }
        val onBattery = samples.filter { it.optInt("plug", 0) == 0 }
        val first = samples.firstOrNull()
        val lastBat = onBattery.lastOrNull() ?: samples.lastOrNull()
        val t0 = st.startWall.takeIf { it > 0 } ?: first?.optLong("t") ?: System.currentTimeMillis()
        var t1 = lastBat?.optLong("t") ?: System.currentTimeMillis()

        val ck = checkin?.let { parseCheckin(it) }
        val hist = ck?.takeIf { it.hist.isNotEmpty() }?.let { parseHistory(it) }
        // End at the first plug-in seen in the history too.
        hist?.segs?.firstOrNull { it.s.plugged && it.t0 > t0 + 60_000 }?.let { t1 = min(t1, it.t0) }
        val durMs = max(1L, t1 - t0)
        val hours = durMs / 3_600_000.0

        o.put("started", Report.iso(t0))
        o.put("ended", Report.iso(t1))
        o.put("duration_s", durMs / 1000)
        o.put("stop_reason", stopReason)
        o.put("options", JSONObject().put("interval_min", st.intervalMs / 60_000).put("duration_min", st.durationMin).put("auto_started", st.autoStarted))
        o.put("privilege", JSONObject().put("batterystats", checkinHow).put("reset", st.reset)
            .put("kernel_wakeup_sources", if (wsStart != null && wsEnd != null) "root" else "none"))

        // ---- drain (fuel gauge)
        val cap = ck?.capacity?.takeIf { it > 0 }?.toDouble()
        val cc0 = first?.optLong("cc", -1) ?: -1
        val cc1 = lastBat?.optLong("cc", -1) ?: -1
        val lvl0 = first?.optInt("lvl", -1) ?: -1
        val lvl1 = lastBat?.optInt("lvl", -1) ?: -1
        val usedMah = if (cc0 > 0 && cc1 > 0) (cc0 - cc1) / 1000.0 else Double.NaN
        val usedPct = if (lvl0 >= 0 && lvl1 >= 0) lvl0 - lvl1 else -1
        val drain = JSONObject()
            .put("start_level", lvl0).put("end_level", lvl1).put("used_pct", usedPct)
            .put("used_mah", r1(usedMah)).put("mah_per_h", r1(usedMah / hours)).put("avg_ma", r1(usedMah / hours))
            .put("pct_per_h", r2(usedPct / hours))
        if (cap != null) drain.put("capacity_mah", cap.toLong())
        if (ck != null && ck.dc.size >= 10) drain.put("batterystats_mah", JSONObject()
            .put("total", ck.dc[4]).put("screen_off", ck.dc[5]).put("screen_doze", ck.dc[7]).put("light_doze", ck.dc[8]).put("deep_doze", ck.dc[9]))
        o.put("drain", drain)

        // ---- charge points + state segments (history when available, else samples)
        val pts: List<Pt>
        val segs: List<Seg>
        val source: String
        val hPts = hist?.pts?.filter { it.t in t0..t1 }.orEmpty()
        if (hist != null && hPts.size >= 3) {
            source = "batterystats history"
            segs = clipSegs(hist.segs, t0, t1)
            pts = hPts
        } else {
            source = "app samples (every ${st.intervalMs / 60_000} min; screen state per interval is approximate)"
            pts = onBattery.filter { it.optLong("cc", -1) > 0 }.map { Pt(it.getLong("t"), it.getLong("cc") / 1000.0, it.optInt("lvl", -1)) }
            val sg = ArrayList<Seg>()
            for (i in 0 until onBattery.size - 1) {
                val s = onBattery[i]
                val hs = HState(
                    screen = if (s.optBoolean("scr")) "on" else "off",
                    wifiConn = s.optString("net") == "wifi",
                    pst = if (s.optBoolean("air")) "off" else "in",
                    rat = s.optString("rat", "none"), sig = s.optInt("sig", 0).toString(),
                )
                sg += Seg(s.getLong("t"), onBattery[i + 1].getLong("t"), hs)
            }
            segs = sg
        }
        o.put("timeline_source", source)

        // ---- split drain by state: pure intervals give rates, mixed ones are shared by time x rate.
        val keyMs = HashMap<String, Long>()
        for (s in segs) keyMs.merge(s.s.key, s.t1 - s.t0, Long::plus)
        val pureMah = HashMap<String, Double>(); val pureMs = HashMap<String, Long>()
        val ivals = ArrayList<Pair<Map<String, Long>, Double>>()
        for (i in 0 until pts.size - 1) {
            val a = pts[i]; val b = pts[i + 1]
            if (b.t <= a.t) continue
            val ov = overlap(segs, a.t, b.t) { it.key }
            val d = a.mah - b.mah
            ivals += ov to d
            val tot = ov.values.sum()
            val top = ov.maxByOrNull { it.value }
            if (top != null && tot > 0 && top.value >= tot * 0.98) {
                pureMah.merge(top.key, d, Double::plus); pureMs.merge(top.key, tot, Long::plus)
            }
        }
        val avgRate = if (pts.size >= 2) (pts.first().mah - pts.last().mah) / max(1L, pts.last().t - pts.first().t) else 0.0 // mAh per ms
        val rate = { k: String -> pureMs[k]?.takeIf { it > 0 }?.let { pureMah.getValue(k) / it }?.takeIf { it > 0 } ?: avgRate }
        val keyMah = HashMap<String, Double>()
        for ((ov, d) in ivals) {
            val w = ov.mapValues { (k, ms) -> ms * rate(k) }
            val ws = w.values.sum()
            if (ws <= 0) { val tot = ov.values.sum().toDouble(); for ((k, ms) in ov) keyMah.merge(k, d * ms / max(1.0, tot), Double::plus) }
            else for ((k, x) in w) keyMah.merge(k, d * x / ws, Double::plus)
        }
        fun part(ms: Long, mah: Double) = JSONObject().put("s", ms / 1000).put("time", dur(ms)).put("mah", r1(mah))
            .put("mah_per_h", r1(if (ms > 0) mah / (ms / 3_600_000.0) else 0.0))
            .put("pct_per_h", if (cap != null && ms > 0) r2(mah / cap * 100 / (ms / 3_600_000.0)) else JSONObject.NULL)
        fun group(sel: (String) -> String?): JSONObject {
            val ms = HashMap<String, Long>(); val mah = HashMap<String, Double>()
            for ((k, v) in keyMs) sel(k)?.let { ms.merge(it, v, Long::plus) }
            for ((k, v) in keyMah) sel(k)?.let { mah.merge(it, v, Double::plus) }
            val g = JSONObject()
            for (k in ms.keys.sortedByDescending { ms[it] }) g.put(k, part(ms.getValue(k), mah[k] ?: 0.0))
            return g
        }
        o.put("by_screen", group { it.substringBefore('|') })
        o.put("by_connectivity_screen_off", group { k -> if (k.startsWith("off|")) k.substringAfter('|') else null })
        o.put("by_connectivity", group { it.substringAfter('|') })
        o.put("by_state", group { it })

        // ---- floor: lowest drain over >= 30 min of continuous screen off.
        val floorWin = 30 * 60_000L
        val pureOff = BooleanArray(max(0, pts.size - 1)) { i ->
            val ov = overlap(segs, pts[i].t, pts[i + 1].t) { it.screen }
            val tot = ov.values.sum()
            tot > 0 && (ov["off"] ?: 0L) >= tot * 0.99
        }
        var floorMa = Double.NaN; var floorAt = 0L; var floorConn = ""
        for (i in 0 until pts.size - 1) {
            var j = i
            var ok = true
            while (j < pts.size - 1 && pts[j].t - pts[i].t < floorWin) { if (!pureOff[j]) { ok = false; break }; j++ }
            if (!ok || pts[j].t - pts[i].t < floorWin) continue
            val ma = (pts[i].mah - pts[j].mah) / ((pts[j].t - pts[i].t) / 3_600_000.0)
            if (floorMa.isNaN() || ma < floorMa) {
                floorMa = ma; floorAt = pts[i].t
                floorConn = overlap(segs, pts[i].t, pts[j].t) { it.conn }.maxByOrNull { it.value }?.key.orEmpty()
            }
        }
        val offMs = keyMs.filterKeys { it.startsWith("off|") }.values.sum()
        val offMah = keyMah.filterKeys { it.startsWith("off|") }.values.sum()
        val offAvg = if (offMs > 0) offMah / (offMs / 3_600_000.0) else Double.NaN
        o.put("floor", JSONObject().put("floor_ma", if (floorMa.isNaN()) JSONObject.NULL else r1(floorMa))
            .put("window_min", floorWin / 60_000).put("at", if (floorAt > 0) Report.iso(floorAt) else JSONObject.NULL)
            .put("connectivity", floorConn).put("screen_off_avg_ma", r1(offAvg)))

        // ---- per hour
        val hourly = JSONArray()
        var hs = t0
        while (hs < t1 && pts.size >= 2) {
            val he = min(hs + 3_600_000L, t1)
            val mah = interp(pts, hs) { it.mah } - interp(pts, he) { it.mah }
            val l0 = interp(pts, hs) { it.lvl.toDouble() }; val l1 = interp(pts, he) { it.lvl.toDouble() }
            val h = (he - hs) / 3_600_000.0
            val scr = overlap(segs, hs, he) { it.screen }
            val conn = overlap(segs, hs, he) { it.conn }.maxByOrNull { it.value }?.key.orEmpty()
            if (he - hs >= 5 * 60_000L) hourly.put(JSONObject()
                .put("from", Report.iso(hs).substring(11, 16)).put("to", Report.iso(he).substring(11, 16))
                .put("mah", r1(mah)).put("mah_per_h", r1(mah / h)).put("pct", r1(l0 - l1)).put("pct_per_h", r2((l0 - l1) / h))
                .put("screen_on_min", ((scr["on"] ?: 0L) / 60_000)).put("aod_min", ((scr["doze"] ?: 0L) / 60_000)).put("connectivity", conn))
            hs = he
        }
        o.put("hourly", hourly)

        // ---- awake / wake-ups
        val awake = JSONObject()
        if (ck != null && ck.bt.size >= 8) {
            awake.put("on_battery_s", ck.bt[1] / 1000).put("awake_s", ck.bt[2] / 1000).put("awake_pct", pct(ck.bt[2], ck.bt[1]))
                .put("screen_off_s", ck.bt[6] / 1000).put("screen_off_awake_s", ck.bt[7] / 1000).put("screen_off_awake_pct", pct(ck.bt[7], ck.bt[6]))
            o.put("stats_window_s", ck.bt[1] / 1000)
        } else if (first != null && lastBat != null) {
            val dEr = lastBat.optLong("er") - first.optLong("er"); val dUp = lastBat.optLong("up") - first.optLong("up")
            if (dEr > 0 && dUp >= 0) awake.put("awake_s", dUp / 1000).put("awake_pct", pct(dUp, dEr)).put("source", "app uptime clock")
        }
        if (hist != null && source.startsWith("batterystats")) {
            val n = hist.wakeupTimes.count { it in t0..t1 }
            awake.put("cpu_wakeups", n).put("cpu_wakeups_per_h", r1(n / hours))
            val runMs = segs.filter { it.s.running }.sumOf { it.t1 - it.t0 }
            val runOffMs = segs.filter { it.s.running && it.s.screen == "off" }.sumOf { it.t1 - it.t0 }
            awake.put("history_awake_s", runMs / 1000).put("history_screen_off_awake_s", runOffMs / 1000)
            awake.put("history_screen_off_awake_pct", pct(runOffMs, offMs))
        }
        if (suspend0 >= 0 && suspend1 >= suspend0) awake.put("kernel_suspends", suspend1 - suspend0).put("kernel_suspends_per_h", r1((suspend1 - suspend0) / hours))
        o.put("awake", awake)

        // ---- modem / radio
        val modem = JSONObject()
        if (ck != null) {
            if (ck.m.size >= 14) modem.put("radio_active_s", ck.m[4] / 1000).put("radio_active_count", ck.m[13])
                .put("radio_active_pct", pct(ck.m[4], ck.bt.getOrNull(1) ?: durMs))
            if (ck.sgt.isNotEmpty()) {
                val tot = ck.sgt.take(5).sum()
                val sg = JSONObject(); for (i in 0 until min(5, ck.sgt.size)) sg.put(SIG_NAMES[i], pct(ck.sgt[i], tot))
                modem.put("signal_pct", sg)
            }
            if (ck.dct.isNotEmpty()) {
                val r = JSONObject()
                ck.dct.withIndex().filter { it.value > 0 }.sortedByDescending { it.value }
                    .forEach { iv -> r.put(RAT_NAMES.getOrElse(iv.index) { i -> "type$i" }, iv.value / 1000) }
                modem.put("rat_time_s", r)
            }
            if (ck.sst.isNotEmpty()) modem.put("signal_scanning_s", ck.sst[0] / 1000)
        }
        if (hist != null && source.startsWith("batterystats")) {
            val pst = overlap(segs, t0, t1) { it.pst }
            modem.put("service_state_s", JSONObject().also { j -> pst.forEach { (k, v) -> j.put(k, v / 1000) } })
            val radioOff = overlap(segs, t0, t1) { if (it.radio && it.screen == "off") "on" else "x" }["on"] ?: 0L
            modem.put("radio_active_screen_off_s", radioOff / 1000).put("radio_active_screen_off_pct", pct(radioOff, offMs))
        }
        o.put("modem", modem)

        // ---- per app
        val apps = ck?.apps?.values?.filter { it.uid >= 0 }.orEmpty()
        fun appJson(a: App): JSONObject {
            val j = JSONObject().put("uid", a.uid).put("package", uidName(c, ck!!, a.uid))
                .put("wakelock_s", r1(a.wakelockMs / 1000.0)).put("alarm_wakeups", a.alarms).put("radio_wakeups", a.radioWakeups)
                .put("mobile_radio_s", r1(a.mobileRadioMs / 1000.0)).put("mobile_kb", a.mobileBytes / 1024).put("wifi_kb", a.wifiBytes / 1024)
                .put("cpu_s", r1(a.cpuMs / 1000.0)).put("gps_s", r1(a.gpsMs / 1000.0)).put("sensor_s", r1(a.sensorMs / 1000.0))
                .put("fgs_s", a.fgsMs / 1000).put("top_s", a.topMs / 1000).put("jobs", a.jobs).put("job_s", r1(a.jobMs / 1000.0))
            a.wlTags.maxByOrNull { it.value }?.let { j.put("top_wakelock", Redact.text(it.key)).put("top_wakelock_s", r1(it.value / 1000.0)) }
            a.alarmTags.maxByOrNull { it.value }?.let { j.put("top_alarm", Redact.text(it.key)).put("top_alarm_n", it.value) }
            return j
        }
        val score = { a: App -> a.mobileRadioMs + a.wakelockMs + a.cpuMs / 2 + a.gpsMs + a.wakeups * 2_000 + a.sensorMs / 10 }
        val appArr = JSONArray()
        apps.filter { score(it) > 0 }.sortedByDescending(score).take(40).forEach { appArr.put(appJson(it)) }
        o.put("apps", appArr)
        fun top(sel: (App) -> Long): JSONArray {
            val arr = JSONArray()
            apps.filter { sel(it) > 0 }.sortedByDescending(sel).take(5).forEach { arr.put(appJson(it)) }
            return arr
        }
        o.put("top", JSONObject()
            .put("mobile_radio", top { it.mobileRadioMs }).put("wakeups", top { it.wakeups }).put("wakelock", top { it.wakelockMs })
            .put("cpu", top { it.cpuMs }).put("mobile_data", top { it.mobileBytes }).put("wifi_data", top { it.wifiBytes })
            .put("gps", top { it.gpsMs }).put("sensors", top { it.sensorMs }).put("fgs", top { it.fgsMs }))

        // ---- kernel
        val kernel = JSONObject()
        if (ck != null) {
            val wrArr = JSONArray()
            if (hist != null && hist.wakeReasons.isNotEmpty()) {
                hist.wakeReasons.entries.sortedByDescending { it.value }.take(15).forEach { (n, cnt) ->
                    wrArr.put(JSONObject().put("reason", Redact.text(n)).put("count", cnt).put("per_h", r1(cnt / hours)))
                }
                kernel.put("wakeup_reasons_source", "history")
            } else {
                ck.wr.sortedByDescending { it.third }.take(15).forEach { (n, ms, cnt) ->
                    wrArr.put(JSONObject().put("reason", Redact.text(n)).put("count", cnt).put("per_h", r1(cnt / hours)).put("s", r1(ms / 1000.0)))
                }
                kernel.put("wakeup_reasons_source", "aggregate")
            }
            kernel.put("wakeup_reasons", wrArr)
            val kw = JSONArray()
            ck.kwl.filter { it.second > 0 }.sortedByDescending { it.second }.take(15).forEach { (n, ms, cnt) ->
                kw.put(JSONObject().put("name", Redact.text(n)).put("s", r1(ms / 1000.0)).put("count", cnt))
            }
            kernel.put("wake_locks", kw)
        }
        if (wsStart != null && wsEnd != null) kernel.put("wakeup_sources", wakeupDiff(wsStart, wsEnd, hours))
        o.put("kernel", kernel)

        // ---- own share
        val me = android.os.Process.myUid()
        val self = JSONObject().put("package", c.packageName).put("samples", samples.size)
        val meApp = ck?.apps?.get(me)
        if (meApp != null) {
            val allWakeups = apps.sumOf { it.wakeups }
            val allCpu = apps.sumOf { it.cpuMs }
            self.put("alarm_wakeups", meApp.alarms).put("wakelock_s", r1(meApp.wakelockMs / 1000.0)).put("cpu_s", r1(meApp.cpuMs / 1000.0))
                .put("share_of_wakeups_pct", pct(meApp.wakeups, allWakeups)).put("share_of_cpu_pct", pct(meApp.cpuMs, allCpu))
        }
        o.put("self", self)

        // ---- compact samples
        val sArr = JSONArray()
        for (s in samples) sArr.put(JSONObject().put("t", Report.iso(s.optLong("t")).substring(11, 19)).put("tag", s.optString("tag"))
            .put("lvl", s.opt("lvl")).put("mah", r1(s.optLong("cc", -1) / 1000.0)).put("ma", r1(s.optLong("cur", 0) / 1000.0))
            .put("mv", s.opt("mv")).put("temp", s.opt("temp")).put("screen", s.optBoolean("scr")).put("doze", s.optBoolean("doze"))
            .put("air", s.optBoolean("air")).put("wifi_on", s.optBoolean("wifi_on")).put("net", s.optString("net"))
            .put("rat", s.optString("rat")).put("sig", s.opt("sig") ?: JSONObject.NULL).put("plug", s.optInt("plug")))
        o.put("samples", sArr)

        o.put("summary", JSONArray(summary(o)))
        return o
    }

    private fun wakeupDiff(a: String, b: String, hours: Double): JSONArray {
        fun parse(t: String): Map<String, Map<String, Long>> {
            val names = HashMap<String, String>()
            val vals = HashMap<String, HashMap<String, Long>>()
            for (line in t.lineSequence()) {
                val dir = line.substringBefore('/', "")
                val rest = line.substringAfter('/', "")
                val field = rest.substringBefore(':')
                val v = rest.substringAfter(':', "")
                if (dir.isEmpty() || field.isEmpty()) continue
                if (field == "name") names[dir] = v.trim() else v.trim().toLongOrNull()?.let { vals.getOrPut(dir) { HashMap() }[field] = it }
            }
            val out = HashMap<String, Map<String, Long>>()
            for ((d, n) in names) {
                val m = vals[d] ?: continue
                val prev = out[n]
                out[n] = if (prev == null) m else (prev.keys + m.keys).associateWith { (prev[it] ?: 0) + (m[it] ?: 0) }
            }
            return out
        }
        val s = parse(a); val e = parse(b)
        val rows = ArrayList<JSONObject>()
        for ((n, m) in e) {
            val p = s[n] ?: emptyMap()
            val wk = (m["wakeup_count"] ?: 0) - (p["wakeup_count"] ?: 0)
            val ac = (m["active_count"] ?: 0) - (p["active_count"] ?: 0)
            val ms = (m["total_time_ms"] ?: 0) - (p["total_time_ms"] ?: 0)
            if (wk <= 0 && ms <= 0 && ac <= 0) continue
            rows += JSONObject().put("name", Redact.text(n)).put("wakeups", wk).put("wakeups_per_h", r1(wk / hours)).put("active", ac).put("s", r1(ms / 1000.0))
        }
        val arr = JSONArray()
        rows.sortedWith(compareByDescending<JSONObject> { it.getLong("wakeups") }.thenByDescending { it.getDouble("s") }).take(20).forEach { arr.put(it) }
        return arr
    }

    // ------------------------------------------------------------------ text

    private fun appLine(j: JSONObject, metric: String): String {
        val name = j.optString("package")
        val v = when (metric) {
            "mobile_radio" -> "${dur((j.optDouble("mobile_radio_s") * 1000).roundToLong())} radio"
            "wakeups" -> "${j.optLong("alarm_wakeups") + j.optLong("radio_wakeups")} wake-ups (${j.optLong("alarm_wakeups")} alarms, ${j.optLong("radio_wakeups")} network)"
            "wakelock" -> "${dur((j.optDouble("wakelock_s") * 1000).roundToLong())} wake lock" + (j.optString("top_wakelock").takeIf { it.isNotEmpty() }?.let { " (top: ${it.take(60)})" } ?: "")
            "cpu" -> "${fmt(j.optDouble("cpu_s"))} s CPU"
            "mobile_data" -> "${j.optLong("mobile_kb")} KB mobile"
            "wifi_data" -> "${j.optLong("wifi_kb")} KB Wi-Fi"
            "gps" -> "${dur((j.optDouble("gps_s") * 1000).roundToLong())} GPS"
            "sensors" -> "${dur((j.optDouble("sensor_s") * 1000).roundToLong())} sensors"
            "fgs" -> "${dur(j.optLong("fgs_s") * 1000)} foreground service"
            else -> ""
        }
        return "$name — $v"
    }

    private fun summary(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        val d = o.getJSONObject("drain")
        val hours = o.getLong("duration_s") / 3600.0
        out += "Recorded ${dur(o.getLong("duration_s") * 1000)} (${o.getString("started").substring(11, 16)} → ${o.getString("ended").substring(11, 16)}), ended: ${o.getString("stop_reason")}."
        out += "Battery ${d.optInt("start_level")}% → ${d.optInt("end_level")}%: ${fmt(d.optDouble("used_mah"), 0)} mAh used, " +
            "${fmt(d.optDouble("mah_per_h"))} mAh/h (${fmt(d.optDouble("pct_per_h"), 2)} %/h), average ${fmt(d.optDouble("avg_ma"))} mA."
        val bs = o.getJSONObject("by_screen")
        for (k in listOf("off", "doze", "on")) bs.optJSONObject(k)?.let {
            val label = mapOf("off" to "Screen off", "doze" to "Always-on display", "on" to "Screen on")[k]
            out += "$label: ${it.getString("time")}, ${fmt(it.optDouble("mah"), 0)} mAh, ${fmt(it.optDouble("mah_per_h"))} mA average."
        }
        val f = o.getJSONObject("floor")
        if (!f.isNull("floor_ma")) out += "Floor vs average (screen off): lowest ${f.optInt("window_min")}-min window ${fmt(f.optDouble("floor_ma"))} mA " +
            "(${f.optString("connectivity")}) vs average ${fmt(f.optDouble("screen_off_avg_ma"))} mA."
        val conn = o.getJSONObject("by_connectivity_screen_off")
        if (conn.length() > 0) out += "Screen off by connectivity: " + conn.keys().asSequence().joinToString("; ") { k ->
            val j = conn.getJSONObject(k); "$k ${j.getString("time")} at ${fmt(j.optDouble("mah_per_h"))} mA"
        } + "."
        val a = o.getJSONObject("awake")
        val parts = ArrayList<String>()
        if (a.has("screen_off_awake_pct")) parts += "CPU awake ${a.optDouble("screen_off_awake_pct")}% of screen-off time"
        else if (a.has("awake_pct")) parts += "CPU awake ${a.optDouble("awake_pct")}% of the time"
        if (a.has("cpu_wakeups_per_h")) parts += "${fmt(a.optDouble("cpu_wakeups_per_h"), 0)} wake-ups/h"
        if (a.has("kernel_suspends_per_h")) parts += "${fmt(a.optDouble("kernel_suspends_per_h"), 0)} suspends/h"
        if (parts.isNotEmpty()) out += parts.joinToString(", ") + "."
        val m = o.getJSONObject("modem")
        if (m.has("radio_active_s")) {
            var s = "Mobile radio active ${dur(m.getLong("radio_active_s") * 1000)} (${m.optDouble("radio_active_pct")}%)"
            if (m.has("radio_active_screen_off_pct")) s += ", ${m.optDouble("radio_active_screen_off_pct")}% of screen-off time"
            m.optJSONObject("signal_pct")?.let { sg -> s += "; signal " + sg.keys().asSequence().filter { sg.optDouble(it) > 0 }.joinToString(" ") { "$it ${sg.optDouble(it)}%" } }
            m.optJSONObject("rat_time_s")?.let { r -> if (r.length() > 0) s += "; RAT " + r.keys().asSequence().joinToString(" ") { "$it ${dur(r.getLong(it) * 1000)}" } }
            out += "$s."
        }
        val top = o.getJSONObject("top")
        for ((k, title) in listOf("mobile_radio" to "Top 5 by mobile radio time", "wakeups" to "Top 5 by wake-ups", "wakelock" to "Top 5 by wake lock time")) {
            val arr = top.optJSONArray(k) ?: continue
            if (arr.length() == 0) continue
            out += "$title:"
            for (i in 0 until arr.length()) out += "  ${i + 1}. " + appLine(arr.getJSONObject(i), k)
        }
        val kr = o.getJSONObject("kernel")
        kr.optJSONArray("wakeup_reasons")?.takeIf { it.length() > 0 }?.let { arr ->
            out += "Top kernel wakeup reasons: " + (0 until min(5, arr.length())).joinToString("; ") { val j = arr.getJSONObject(it); "${j.optString("reason")} ${fmt(j.optDouble("per_h"), 0)}/h" }
        }
        kr.optJSONArray("wakeup_sources")?.takeIf { it.length() > 0 }?.let { arr ->
            out += "Top kernel wakeup sources: " + (0 until min(5, arr.length())).joinToString("; ") { val j = arr.getJSONObject(it); "${j.optString("name")} ${j.optLong("wakeups")}× ${fmt(j.optDouble("s"))} s" }
        }
        val self = o.getJSONObject("self")
        if (self.has("alarm_wakeups")) out += "HW Test itself: ${self.optLong("alarm_wakeups")} alarm wake-ups, ${self.optDouble("cpu_s")} s CPU, " +
            "${self.optDouble("wakelock_s")} s wake lock (${self.optDouble("share_of_wakeups_pct")}% of app wake-ups, ${self.optDouble("share_of_cpu_pct")}% of CPU)."
        else out += "HW Test itself: ${self.optInt("samples")} samples (${fmt(self.optInt("samples") / max(hours, 0.01), 1)}/h); per-uid stats not available."
        val priv = o.getJSONObject("privilege")
        if (priv.optString("batterystats") == "none") out += "No root/DUMP access: per-app and kernel attribution missing, only drain and states."
        else if (o.optLong("stats_window_s") > o.getLong("duration_s") + 900) out += "Note: batterystats was not reset, per-app numbers cover ${dur(o.optLong("stats_window_s") * 1000)} (since last charge)."
        return out
    }

    fun toText(o: JSONObject): String {
        val sb = StringBuilder()
        val d = o.getJSONObject("device")
        sb.append("HW Test battery log (schema ${o.getInt("schema")}, app ${o.optString("app_version")})\n")
        sb.append("Device: ${d.optString("manufacturer")} ${d.optString("model")} (${d.optString("device")}), Android ${d.optString("android")}, ${d.optString("build_display")}\n")
        sb.append("Window: ${o.getString("started")} → ${o.getString("ended")}  (${dur(o.getLong("duration_s") * 1000)})  stop: ${o.getString("stop_reason")}\n")
        val p = o.getJSONObject("privilege")
        sb.append("Data: batterystats via ${p.optString("batterystats")}, reset ${p.optString("reset")}, kernel wakeup sources ${p.optString("kernel_wakeup_sources")}\n")
        sb.append("Timeline: ${o.optString("timeline_source")}\n\n")
        sb.append("SUMMARY\n")
        val s = o.getJSONArray("summary")
        for (i in 0 until s.length()) sb.append("  ").append(s.getString(i)).append('\n')

        fun table(title: String, g: JSONObject) {
            if (g.length() == 0) return
            sb.append("\n$title\n")
            sb.append(String.format(Locale.ROOT, "  %-22s %14s %9s %9s %8s\n", "state", "time", "mAh", "mA avg", "%/h"))
            for (k in g.keys()) {
                val j = g.getJSONObject(k)
                sb.append(String.format(Locale.ROOT, "  %-22s %14s %9.1f %9.1f %8s\n", k, j.getString("time"), j.optDouble("mah"), j.optDouble("mah_per_h"),
                    if (j.isNull("pct_per_h")) "-" else fmt(j.optDouble("pct_per_h"), 2)))
            }
        }
        table("DRAIN BY SCREEN", o.getJSONObject("by_screen"))
        table("DRAIN BY CONNECTIVITY (screen off)", o.getJSONObject("by_connectivity_screen_off"))
        table("DRAIN BY CONNECTIVITY (all)", o.getJSONObject("by_connectivity"))
        table("DRAIN BY STATE (screen|connectivity)", o.getJSONObject("by_state"))

        val hr = o.getJSONArray("hourly")
        if (hr.length() > 0) {
            sb.append("\nPER HOUR\n")
            sb.append(String.format(Locale.ROOT, "  %-13s %8s %8s %6s %8s %7s %5s  %s\n", "time", "mAh", "mA avg", "%", "%/h", "scr min", "aod", "connectivity"))
            for (i in 0 until hr.length()) {
                val j = hr.getJSONObject(i)
                sb.append(String.format(Locale.ROOT, "  %-13s %8.1f %8.1f %6.1f %8.2f %7d %5d  %s\n", "${j.getString("from")}-${j.getString("to")}",
                    j.optDouble("mah"), j.optDouble("mah_per_h"), j.optDouble("pct"), j.optDouble("pct_per_h"), j.optInt("screen_on_min"), j.optInt("aod_min"), j.optString("connectivity")))
            }
        }

        val apps = o.getJSONArray("apps")
        if (apps.length() > 0) {
            sb.append("\nAPPS (ranked by radio + wake lock + CPU + wake-ups; times, not mAh; *sensor time summed over sensors)\n")
            sb.append(String.format(Locale.ROOT, "  %-44s %9s %8s %7s %7s %9s %9s %8s %7s %7s %7s\n",
                "package", "radio", "wakelk", "alarms", "netwk", "mob KB", "wifi KB", "cpu s", "gps", "sensor*", "fgs"))
            for (i in 0 until apps.length()) {
                val j = apps.getJSONObject(i)
                sb.append(String.format(Locale.ROOT, "  %-44s %9s %8s %7d %7d %9d %9d %8.1f %7s %7s %7s\n",
                    j.optString("package").take(44), dur((j.optDouble("mobile_radio_s") * 1000).roundToLong()), dur((j.optDouble("wakelock_s") * 1000).roundToLong()),
                    j.optLong("alarm_wakeups"), j.optLong("radio_wakeups"), j.optLong("mobile_kb"), j.optLong("wifi_kb"), j.optDouble("cpu_s"),
                    dur((j.optDouble("gps_s") * 1000).roundToLong()), dur((j.optDouble("sensor_s") * 1000).roundToLong()), dur(j.optLong("fgs_s") * 1000)))
                val extra = listOfNotNull(
                    j.optString("top_wakelock").takeIf { it.isNotEmpty() }?.let { "wake lock: $it ${j.optDouble("top_wakelock_s")} s" },
                    j.optString("top_alarm").takeIf { it.isNotEmpty() }?.let { "alarm: $it ×${j.optLong("top_alarm_n")}" },
                )
                if (extra.isNotEmpty()) sb.append("      ${extra.joinToString("  |  ").take(160)}\n")
            }
        }
        val top = o.getJSONObject("top")
        for ((k, title) in listOf("cpu" to "TOP CPU", "mobile_data" to "TOP MOBILE DATA", "wifi_data" to "TOP WI-FI DATA", "gps" to "TOP GPS", "sensors" to "TOP SENSORS", "fgs" to "TOP FOREGROUND SERVICE")) {
            val arr = top.optJSONArray(k) ?: continue
            if (arr.length() == 0) continue
            sb.append("\n$title\n")
            for (i in 0 until arr.length()) sb.append("  ${i + 1}. ").append(appLine(arr.getJSONObject(i), k)).append('\n')
        }

        val kr = o.getJSONObject("kernel")
        kr.optJSONArray("wakeup_reasons")?.takeIf { it.length() > 0 }?.let { arr ->
            sb.append("\nKERNEL WAKEUP REASONS (${kr.optString("wakeup_reasons_source")})\n")
            for (i in 0 until arr.length()) { val j = arr.getJSONObject(i); sb.append(String.format(Locale.ROOT, "  %6d  %7.1f/h  %s\n", j.optLong("count"), j.optDouble("per_h"), j.optString("reason"))) }
        }
        kr.optJSONArray("wakeup_sources")?.takeIf { it.length() > 0 }?.let { arr ->
            sb.append("\nKERNEL WAKEUP SOURCES (/sys/class/wakeup delta)\n")
            sb.append(String.format(Locale.ROOT, "  %8s %8s %9s  %s\n", "wakeups", "active", "time s", "name"))
            for (i in 0 until arr.length()) { val j = arr.getJSONObject(i); sb.append(String.format(Locale.ROOT, "  %8d %8d %9.1f  %s\n", j.optLong("wakeups"), j.optLong("active"), j.optDouble("s"), j.optString("name"))) }
        }
        kr.optJSONArray("wake_locks")?.takeIf { it.length() > 0 }?.let { arr ->
            sb.append("\nKERNEL WAKE LOCKS (batterystats)\n")
            for (i in 0 until arr.length()) { val j = arr.getJSONObject(i); sb.append(String.format(Locale.ROOT, "  %9.1f s %7d×  %s\n", j.optDouble("s"), j.optLong("count"), j.optString("name"))) }
        }

        val m = o.getJSONObject("modem")
        if (m.length() > 0) {
            sb.append("\nMODEM\n")
            for (k in m.keys()) sb.append("  $k = ${m.get(k)}\n")
        }
        val a = o.getJSONObject("awake")
        if (a.length() > 0) {
            sb.append("\nAWAKE\n")
            for (k in a.keys()) sb.append("  $k = ${a.get(k)}\n")
        }
        val dr = o.getJSONObject("drain")
        sb.append("\nDRAIN\n")
        for (k in dr.keys()) sb.append("  $k = ${dr.get(k)}\n")

        val sm = o.getJSONArray("samples")
        if (sm.length() > 0) {
            sb.append("\nSAMPLES (*current_now as the fuel gauge reports it; the sign convention differs per device)\n")
            sb.append(String.format(Locale.ROOT, "  %-8s %-5s %4s %8s %8s %5s %5s %-4s %-4s %-3s %-8s %-6s %3s\n", "time", "tag", "lvl", "mAh", "cur mA*", "mV", "°C", "scr", "doze", "air", "net", "rat", "sig"))
            for (i in 0 until sm.length()) {
                val j = sm.getJSONObject(i)
                sb.append(String.format(Locale.ROOT, "  %-8s %-5s %4s %8.1f %8.1f %5s %5s %-4s %-4s %-3s %-8s %-6s %3s\n", j.optString("t"), j.optString("tag").take(5),
                    j.opt("lvl"), j.optDouble("mah"), j.optDouble("ma"), j.opt("mv"), j.opt("temp"), if (j.optBoolean("screen")) "on" else "off",
                    if (j.optBoolean("doze")) "yes" else "no", if (j.optBoolean("air")) "yes" else "no", j.optString("net"), j.optString("rat"), j.opt("sig")))
            }
        }
        return sb.toString()
    }
}
