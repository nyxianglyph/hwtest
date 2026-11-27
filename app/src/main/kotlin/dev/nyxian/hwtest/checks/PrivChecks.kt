package dev.nyxian.hwtest.checks

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import dev.nyxian.hwtest.CheckDef
import dev.nyxian.hwtest.Ctx
import dev.nyxian.hwtest.Mode
import dev.nyxian.hwtest.Priv
import dev.nyxian.hwtest.Redact
import dev.nyxian.hwtest.SkipException
import dev.nyxian.hwtest.check
import dev.nyxian.hwtest.sleepMs
import dev.nyxian.hwtest.waitUntil
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * System health checks that need shell (adb instrument) or root. Without either they SKIP.
 * Commands run without shell syntax (see [Priv]); filtering happens here.
 */
object PrivChecks {

    fun all(): List<CheckDef> = listOf(selinux(), avc(), services(), crashes(), dmesg(), hals(), kernel(), thermalZones(), charging(), wifiToggle())

    private fun need(c: Ctx, rootOnly: Boolean = false) {
        if (rootOnly && !c.priv.root) throw SkipException("needs root")
        if (!c.priv.any) throw SkipException("needs root or adb instrument (shell)")
    }

    private val bootWall: Long get() = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    private val logLock = Any()

    // Logcat (all buffers) is read once and shared by several checks.
    private fun logcat(c: Ctx): List<String> = synchronized(logLock) {
        @Suppress("UNCHECKED_CAST")
        (c.shared["logcat"] as? List<String>) ?: (c.priv.run("logcat -d -b all -v brief", 30_000, 24 shl 20).orEmpty().lines()).also { c.shared["logcat"] = it }
    }

    private fun kmsg(c: Ctx): List<String> = synchronized(logLock) {
        @Suppress("UNCHECKED_CAST")
        (c.shared["dmesg"] as? List<String>) ?: (c.priv.runRoot("dmesg -r", 20_000).orEmpty().lines()).also { c.shared["dmesg"] = it }
    }

    private fun selinux() = check("sys.selinux", "SELinux mode", Mode.PARALLEL, 10_000) { c, s ->
        val mode = Priv.sh("getenforce")?.trim().takeUnless { it.isNullOrEmpty() } ?: c.priv.run("getenforce", 5_000)?.trim()
        if (mode.isNullOrEmpty()) { s.skip("getenforce not readable without shell/root"); return@check }
        s.v("mode", mode)
        s.v("policy_version", c.priv.readFile("/sys/fs/selinux/policyvers")?.trim())
        if (mode.equals("Enforcing", true)) s.pass() else s.fail("SELinux is $mode")
    }

    private val appDomains = listOf("untrusted_app", "isolated_app", "ephemeral_app", "sdk_sandbox", "priv_app", "isolated_compute_app", "mediaprovider_app")
    private val reAvc = Regex("""avc:\s+denied\s+\{\s*([^}]+?)\s*\}""")
    private val reComm = Regex("""comm="([^"]+)"""")
    private val reS = Regex("""scontext=(\S+)""")
    private val reT = Regex("""tcontext=(\S+)""")
    private val reC = Regex("""tclass=(\S+)""")
    private val reP = Regex("""permissive=(\d)""")

    private fun avc() = check("sys.avc", "SELinux denials", Mode.PARALLEL, 60_000) { c, s ->
        need(c)
        val lines = (logcat(c) + kmsg(c)).filter { it.contains("avc:") && it.contains("denied") }
        val groups = HashMap<String, Int>()
        var enforcing = 0
        val appGroups = HashMap<String, Int>()
        var shellCount = 0
        for (l in lines) {
            val perms = reAvc.find(l)?.groupValues?.get(1) ?: continue
            // Strip MLS categories (they encode app uids).
            val sc = reS.find(l)?.groupValues?.get(1)?.removePrefix("u:r:")?.substringBefore(":s0") ?: "?"
            val tc = reT.find(l)?.groupValues?.get(1)?.removePrefix("u:object_r:")?.removePrefix("u:r:")?.substringBefore(":s0") ?: "?"
            val cl = reC.find(l)?.groupValues?.get(1) ?: "?"
            if (sc == "shell") { shellCount++; continue } // adb / this tool's own shell commands
            val app = appDomains.any { sc.startsWith(it) }
            // App domains: comm is the app's thread/package name -> never reported.
            val comm = if (app) "<app>" else reComm.find(l)?.groupValues?.get(1) ?: "?"
            val key = "$sc -> $tc:$cl { $perms } comm=$comm"
            if (app) { appGroups.merge(key, 1, Int::plus); continue }
            if (reP.find(l)?.groupValues?.get(1) == "0") enforcing++
            groups.merge(key, 1, Int::plus)
        }
        // With root, kernel avc lines can appear in both logcat (auditd) and dmesg: line counts may double, groups do not.
        s.v("source", if (c.priv.root) "logcat+dmesg" else "logcat")
        s.v("lines", lines.size)
        s.v("unique_system", groups.size)
        s.v("enforcing_denials_system", enforcing)
        s.v("top_system", groups.entries.sortedByDescending { it.value }.take(40).map { "${it.value}x ${Redact.text(it.key)}" })
        s.v("domains_system", groups.entries.groupBy({ it.key.substringBefore(" ->") }, { it.value }).mapValues { it.value.sum() }.entries.sortedByDescending { it.value }.take(20).associate { it.key to it.value })
        s.v("app_domain_unique", appGroups.size)
        s.v("app_domain_top", appGroups.entries.sortedByDescending { it.value }.take(15).map { "${it.value}x ${Redact.text(it.key)}" })
        s.v("shell_lines_ignored", shellCount)
        if (groups.isEmpty()) s.pass("no system-domain denials (${appGroups.size} app-domain)") else s.fail("${groups.size} unique system-domain denials since log start")
    }

    private val reSvc = Regex("""^\[init\.svc\.([^\]]+)]: \[([^\]]*)]""")
    private val reExit = Regex("""init: (?:Service|Untracked pid \d+) '?([^' ]+)'? \(pid \d+\) (exited with status (\d+)|received signal (\d+))""")
    private val reCrashLoop = Regex("""init: (?:process with updatable components|Service) '([^']+)' .*(?:exited \d+ times|crashed \d+ times)""")

    private fun services() = check("sys.services", "init services", Mode.PARALLEL, 60_000) { c, s ->
        val props = Priv.sh("getprop", timeoutMs = 10_000).orEmpty().lines().ifEmpty { null }
            ?.takeIf { it.any { l -> l.startsWith("[init.svc.") } } ?: c.priv.run("getprop", 10_000).orEmpty().lines()
        val st = props.mapNotNull { reSvc.find(it)?.let { m -> m.groupValues[1] to m.groupValues[2] } }
        if (st.isEmpty()) { s.skip("init.svc properties not readable"); return@check }
        val by = st.groupBy({ it.second }, { it.first })
        s.v("running", by["running"]?.size ?: 0)
        s.v("stopped", by["stopped"]?.sorted())
        s.v("restarting", by["restarting"]?.sorted())
        s.v("other_states", by.filterKeys { it !in setOf("running", "stopped", "restarting") }.mapValues { it.value.sorted() })
        // Exits seen in kernel log (init logs to kmsg) - root, or logcat kernel buffer.
        val klines = if (c.priv.root) kmsg(c) else if (c.priv.any) logcat(c).filter { it.contains("init:") } else emptyList()
        val exits = HashMap<String, Int>()
        val loops = HashSet<String>()
        for (l in klines) {
            reExit.find(l)?.let { m -> val ok = m.groupValues[3] == "0"; if (!ok) exits.merge(m.groupValues[1], 1, Int::plus) }
            reCrashLoop.find(l)?.let { loops += it.groupValues[1] }
        }
        s.v("abnormal_exits", exits.entries.sortedByDescending { it.value }.take(25).associate { it.key to it.value })
        s.v("crash_loop_reports", loops.sorted())
        val looping = exits.filter { it.value >= 3 }.keys + loops
        val restarting = by["restarting"].orEmpty()
        when {
            restarting.isNotEmpty() -> s.fail("restarting: ${restarting.joinToString()}")
            looping.isNotEmpty() -> s.fail("crash looping since boot: ${looping.sorted().joinToString()}")
            else -> s.pass()
        }
    }

    private val reDrop = Regex("""^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) (\S+) \(""")
    private val reProc = Regex("""^Process: (\S+)""")
    private val reTomb = Regex(""">>> (\S+) <<<""")

    private fun crashes() = check("sys.crashes", "Crashes and tombstones since boot", Mode.PARALLEL, 60_000) { c, s ->
        need(c)
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        val boot = bootWall - 60_000
        val list = c.priv.run("dumpsys dropbox", 20_000).orEmpty().lines()
        val tags = HashMap<String, Int>()
        for (l in list) {
            val m = reDrop.find(l) ?: continue
            val t = try { fmt.parse(m.groupValues[1])?.time ?: 0 } catch (_: Throwable) { 0 }
            if (t >= boot) tags.merge(m.groupValues[2], 1, Int::plus)
        }
        val interesting = tags.filterKeys { k -> listOf("crash", "anr", "tombstone", "wtf", "watchdog", "native", "lowmem", "kernel", "panic", "reboot").any { k.contains(it, true) } }
        s.v("dropbox_since_boot", interesting.toSortedMap())
        // Names of crashed system processes (system_* / SYSTEM_* tags only: third-party app names are not reported).
        val names = HashMap<String, Int>()
        for (tag in listOf("system_app_crash", "system_app_native_crash", "system_server_crash", "system_app_anr", "SYSTEM_TOMBSTONE", "system_server_native_crash")) {
            if ((tags[tag] ?: 0) == 0) continue
            val out = c.priv.run("dumpsys dropbox --print $tag", 20_000, 8 shl 20).orEmpty().lines()
            var inRange = false
            for (l in out) {
                reDrop.find(l)?.let { m -> inRange = (try { fmt.parse(m.groupValues[1])?.time ?: 0 } catch (_: Throwable) { 0 }) >= boot }
                if (!inRange) continue
                (reProc.find(l)?.groupValues?.get(1) ?: reTomb.find(l)?.groupValues?.get(1))?.let { names.merge("$tag:${it}", 1, Int::plus) }
            }
        }
        s.v("system_crashers", names.entries.sortedByDescending { it.value }.take(30).associate { it.key to it.value })
        if (c.priv.root) {
            val stat = c.priv.runRoot("stat -c '%Y %n' /data/tombstones/tombstone_*", 10_000).orEmpty().lines()
            val recent = stat.mapNotNull { l -> val p = l.trim().split(" ", limit = 2); if (p.size == 2 && (p[0].toLongOrNull() ?: 0) * 1000 >= boot && !p[1].endsWith(".pb")) p[1] else null }
            s.v("tombstones_since_boot", recent.size)
            val who = HashMap<String, Int>()
            for (f in recent.take(20)) c.priv.runRoot("grep -m1 -h '>>> ' $f", 5_000)?.let { reTomb.find(it)?.groupValues?.get(1)?.let { n -> who.merge(if (n.startsWith("/") || n.startsWith("system_server") || n.startsWith("com.android") || n.startsWith("android.")) n else "<app>", 1, Int::plus) } }
            s.v("tombstone_processes", who)
        }
        val sysCount = interesting.filterKeys { it.startsWith("system_") || it.startsWith("SYSTEM_TOMBSTONE") }.values.sum()
        val serverCrash = (tags["system_server_crash"] ?: 0) + (tags["system_server_native_crash"] ?: 0) + (tags["system_server_watchdog"] ?: 0)
        when {
            serverCrash > 0 -> s.fail("system_server crashed $serverCrash time(s) since boot")
            sysCount > 0 -> s.fail("$sysCount system crash/ANR/tombstone entries since boot")
            else -> s.pass()
        }
    }

    private fun dmesg() = check("sys.dmesg", "Kernel log errors", Mode.PARALLEL, 30_000) { c, s ->
        need(c, rootOnly = true)
        val lines = kmsg(c)
        if (lines.isEmpty()) { s.skip("dmesg empty/unreadable"); return@check }
        val errs = lines.filter { l -> l.startsWith("<") && l.getOrNull(1)?.digitToIntOrNull()?.let { it <= 3 } == true }
            .map { l -> l.substringAfter("] ").replace(Regex("""\b0x[0-9a-fA-F]+\b"""), "0x#").replace(Regex("""\d+"""), "#") }
        val g = errs.groupingBy { Redact.text(it).take(160) }.eachCount()
        s.v("lines_total", lines.size)
        s.v("error_lines", errs.size)
        s.v("unique", g.size)
        s.v("top", g.entries.sortedByDescending { it.value }.take(30).map { "${it.value}x ${it.key}" })
        s.v("panics_oops", lines.count { it.contains("Kernel panic") || it.contains("Oops") || it.contains("BUG:") || it.contains("WARNING: CPU") })
        s.pass("${errs.size} error-level lines (${g.size} unique)")
    }

    private val reVintf = Regex("""^\s*((?:DM|FM|FCM|DCM)\s+)+(\S+/\S+)""")

    private fun hals() = check("sys.hals", "HAL services (declared vs running)", Mode.PARALLEL, 90_000) { c, s ->
        need(c)
        val running = c.priv.run("service list", 15_000).orEmpty().lines().mapNotNull { l ->
            Regex("""^\d+\s+([^\x3A]+):""").find(l)?.groupValues?.get(1)?.trim()
        }.toSet()
        s.v("service_count", running.size)
        // Declared AIDL HALs from the device manifest.
        var declared = c.priv.run("vintf", 20_000).orEmpty().lines().mapNotNull { l ->
            val m = reVintf.find(l) ?: return@mapNotNull null
            val flags = l.substringBefore(m.groupValues[2])
            if (!flags.contains("DM")) return@mapNotNull null
            m.groupValues[2].takeIf { !it.contains("@") && Regex("""\.I[A-Z]\w*/""").containsMatchIn(it) }
        }.toSet()
        var via = "vintf"
        if (declared.isEmpty()) {
            via = "manifest xml"
            val files = listOf("/vendor/etc/vintf/manifest.xml", "/odm/etc/vintf/manifest.xml") +
                (c.priv.run("ls /vendor/etc/vintf/manifest", 5_000).orEmpty().lines().filter { it.endsWith(".xml") }.map { "/vendor/etc/vintf/manifest/$it" }) +
                (c.priv.run("ls /odm/etc/vintf/manifest", 5_000).orEmpty().lines().filter { it.endsWith(".xml") }.map { "/odm/etc/vintf/manifest/$it" })
            declared = files.flatMap { f -> parseManifest(c.priv.readFile(f).orEmpty()) }.toSet()
        }
        s.v("declared_via", via)
        s.v("aidl_declared", declared.size)
        val aidlRunning = running.filter { it.startsWith("android.hardware.") || it.startsWith("vendor.") }.sorted()
        s.v("aidl_hal_services", aidlRunning)
        val notListed = declared.filter { it !in running }.sorted()
        // Lazy HALs are started on demand; a `service check` may start them.
        val missing = notListed.filter { n ->
            val r = c.priv.run("service check $n", 8_000).orEmpty()
            !r.contains(": found")
        }
        s.v("aidl_lazy_or_started_on_check", notListed - missing.toSet())
        s.v("aidl_missing", missing)
        // HIDL.
        val hidlReg = c.priv.run("lshal list -i --neat", 20_000).orEmpty().lines().map { it.trim() }.filter { it.contains("::") }.sorted()
        s.v("hidl_registered", hidlReg)
        val hidlMissing = c.priv.run("lshal list --types=z -i --neat", 20_000).orEmpty().lines().map { it.trim() }.filter { it.contains("::") }.sorted()
        s.v("hidl_declared_not_registered", hidlMissing)
        val all = missing + hidlMissing
        if (declared.isEmpty() && hidlReg.isEmpty()) s.skip("HAL lists not readable")
        else if (all.isEmpty()) s.pass() else s.fail("declared but not running: ${all.joinToString()}")
    }

    private fun parseManifest(xml: String): List<String> {
        val out = ArrayList<String>()
        val halRe = Regex("""<hal[^>]*format="aidl"[^>]*>(.*?)</hal>""", RegexOption.DOT_MATCHES_ALL)
        for (h in halRe.findAll(xml)) {
            val body = h.groupValues[1]
            val name = Regex("""<name>\s*([^<\s]+)\s*</name>""").find(body)?.groupValues?.get(1) ?: continue
            Regex("""<fqname>\s*([^<\s]+)\s*</fqname>""").findAll(body).forEach { out += "$name.${it.groupValues[1].removePrefix("@").substringAfter("::")}" }
            Regex("""<interface>\s*<name>\s*([^<\s]+)\s*</name>(.*?)</interface>""", RegexOption.DOT_MATCHES_ALL).findAll(body).forEach { i ->
                Regex("""<instance>\s*([^<\s]+)\s*</instance>""").findAll(i.groupValues[2]).forEach { out += "$name.${i.groupValues[1]}/${it.groupValues[1]}" }
            }
        }
        return out
    }

    private fun kernel() = check("sys.kernel", "Kernel", Mode.PARALLEL, 10_000) { c, s ->
        s.v("release", System.getProperty("os.version"))
        s.v("uname", Priv.sh("uname", "-a")?.trim()?.let { Redact.text(it) })
        val ver = c.priv.readFile("/proc/version")?.trim()
        s.v("proc_version", ver?.let { Redact.text(it) })
        s.v("page_size", Priv.sh("getconf", "PAGE_SIZE")?.trim())
        s.v("kernelsu", c.priv.root && (c.priv.runRoot("ls /data/adb/ksud", 5_000)?.contains("ksud") == true))
        s.pass()
    }

    private val reTemp = Regex("""Temperature\{mValue=([-\d.]+), mType=(\d+), mName=([^,]+), mStatus=(\d+)""")

    private fun thermalZones() = check("sys.thermal", "Thermal sensors", Mode.BACKGROUND, 30_000) { c, s ->
        need(c)
        val ts = c.priv.run("dumpsys thermalservice", 10_000).orEmpty()
        val hal = ts.substringAfter("Current temperatures from HAL:", "").lines().takeWhile { it.isBlank() || it.contains("Temperature{") }
            .mapNotNull { reTemp.find(it) }.associate { m -> m.groupValues[3] to mapOf("c" to m.groupValues[1].toDoubleOrNull(), "status" to m.groupValues[4].toInt()) }
        s.v("hal_temperatures", hal)
        if (c.priv.root) {
            val z = c.priv.runRoot("for z in /sys/class/thermal/thermal_zone*; do echo \"\$(cat \$z/type) \$(cat \$z/temp)\"; done", 15_000).orEmpty()
            val zones = z.lines().mapNotNull { l -> val p = l.trim().split(" "); if (p.size == 2) p[0] to (p[1].toLongOrNull()?.let { if (kotlin.math.abs(it) > 1000) it / 1000.0 else it.toDouble() }) else null }
            s.v("zones", zones.size)
            s.v("zone_temps", zones.filter { it.second != null && it.second!! > -40 }.associate { it.first to it.second })
        }
        val hot = hal.filter { ((it.value["status"] as? Int) ?: 0) >= 3 }
        if (hal.isEmpty() && !c.priv.root) s.skip("no thermal HAL temperatures") else if (hot.isNotEmpty()) s.fail("severe thermal status: ${hot.keys}") else s.pass()
    }

    private val keepPs = setOf("NAME", "STATUS", "HEALTH", "PRESENT", "ONLINE", "TYPE", "USB_TYPE", "CAPACITY", "VOLTAGE_NOW", "CURRENT_NOW", "CURRENT_MAX",
        "VOLTAGE_MAX", "TEMP", "CHARGE_TYPE", "CHARGE_FULL", "CHARGE_FULL_DESIGN", "CYCLE_COUNT", "INPUT_CURRENT_LIMIT", "CONSTANT_CHARGE_CURRENT",
        "CONSTANT_CHARGE_CURRENT_MAX", "TECHNOLOGY", "CHARGE_COUNTER", "TIME_TO_FULL_NOW", "CURRENT_AVG", "INPUT_SUSPEND", "CHARGE_CONTROL_LIMIT")

    private fun charging() = check("sys.charging", "Charging sysfs / battery service", Mode.PARALLEL, 20_000) { c, s ->
        need(c)
        val bat = c.priv.run("dumpsys battery", 8_000).orEmpty().lines().map { it.trim() }.filter { it.contains(":") && !it.contains("serial", true) }.take(30)
        s.v("dumpsys_battery", bat)
        if (c.priv.root) {
            val raw = c.priv.runRoot("for f in /sys/class/power_supply/*/uevent; do echo \"== \$f\"; cat \$f; done", 15_000).orEmpty()
            val supplies = LinkedHashMap<String, Map<String, String>>()
            var cur: String? = null
            var m = LinkedHashMap<String, String>()
            for (l in raw.lines()) {
                if (l.startsWith("== ")) { cur?.let { supplies[it] = m }; cur = l.removePrefix("== ").removeSuffix("/uevent").substringAfterLast('/'); m = LinkedHashMap(); continue }
                val k = l.substringBefore('=').removePrefix("POWER_SUPPLY_")
                if (k in keepPs) m[k.lowercase()] = l.substringAfter('=')
            }
            cur?.let { supplies[it] = m }
            s.v("power_supply", supplies)
        }
        if (bat.isEmpty()) s.skip("battery service not readable") else s.pass()
    }

    private fun wifiToggle() = check("wifi.toggle", "Wi-Fi off/on cycle + reconnect", Mode.DISRUPTIVE, 90_000) { c, s ->
        if (!c.opts.disruptive) { s.skip("disruptive tests not opted in"); return@check }
        need(c)
        val wm = c.svc<WifiManager>() ?: throw SkipException("no Wi-Fi")
        if (!wm.isWifiEnabled) { s.skip("Wi-Fi is off"); return@check }
        val adbWifi = c.priv.run("settings get global adb_wifi_enabled", 5_000)?.trim()
        if (adbWifi == "1") { s.skip("wireless adb active; toggling Wi-Fi would cut it"); return@check }
        val cm = c.svc<ConnectivityManager>()!!
        fun wifiValidated(): Boolean {
            @Suppress("DEPRECATION")
            return cm.allNetworks.any { n -> cm.getNetworkCapabilities(n)?.let { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } == true }
        }
        val wasConnected = wifiValidated()
        c.onRestore("wifi enabled") { if (!wm.isWifiEnabled) c.priv.run("svc wifi enable", 10_000) }
        val t0 = SystemClock.elapsedRealtime()
        c.priv.run("svc wifi disable", 10_000)
        val off = waitUntil(15_000, 100) { !wm.isWifiEnabled && wm.wifiState == WifiManager.WIFI_STATE_DISABLED }
        s.v("off_ms", if (off) SystemClock.elapsedRealtime() - t0 else -1)
        sleepMs(1500)
        val t1 = SystemClock.elapsedRealtime()
        c.priv.run("svc wifi enable", 10_000)
        val on = waitUntil(15_000, 100) { wm.isWifiEnabled && wm.wifiState == WifiManager.WIFI_STATE_ENABLED }
        s.v("on_ms", if (on) SystemClock.elapsedRealtime() - t1 else -1)
        var reconnectMs = -1L
        if (on && wasConnected) {
            if (waitUntil(40_000, 250) { wifiValidated() }) reconnectMs = SystemClock.elapsedRealtime() - t1
            s.v("reconnect_validated_ms", reconnectMs)
        }
        s.v("restored", wm.isWifiEnabled)
        when {
            !off || !on -> s.fail("state change timed out (off=$off on=$on)")
            wasConnected && reconnectMs < 0 -> s.fail("did not reconnect within 40 s")
            else -> s.pass()
        }
    }
}
