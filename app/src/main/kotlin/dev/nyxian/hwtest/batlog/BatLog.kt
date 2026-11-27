package dev.nyxian.hwtest.batlog

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.telephony.TelephonyManager
import android.util.Log
import dev.nyxian.hwtest.Priv
import dev.nyxian.hwtest.Report
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Overnight battery log.
 *
 * Recording is cheap on purpose: no wake lock loop and no foreground service. A sample is taken at start,
 * then by an exact while-idle alarm every [State.intervalMs] (15 min by default), and at the end.
 * The real attribution comes from `dumpsys batterystats -c` read once at the end (root, or the app itself
 * when it holds DUMP + usage-stats access), after a `--reset` at the start.
 *
 * Stops on: user tap, charger plugged in (charging job + alarm check), or the set duration.
 * Auto-start: "armed" mode polls every minute while plugged and starts at unplug.
 */
object BatLog {
    private const val TAG = "hwtest.batlog"
    const val ACTION_ALARM = "dev.nyxian.hwtest.BATLOG_ALARM"
    const val JOB_PLUG = 7301
    const val DEFAULT_INTERVAL_MS = 15 * 60_000L
    private const val ARM_POLL_MS = 60_000L

    enum class Mode { IDLE, ARMED, RECORDING, STOPPING }

    class State(val o: JSONObject = JSONObject()) {
        var mode: Mode
            get() = runCatching { Mode.valueOf(o.optString("mode", "IDLE")) }.getOrDefault(Mode.IDLE)
            set(v) { o.put("mode", v.name) }
        var startWall: Long get() = o.optLong("start_wall"); set(v) { o.put("start_wall", v) }
        var startElapsed: Long get() = o.optLong("start_elapsed"); set(v) { o.put("start_elapsed", v) }
        var durationMin: Int get() = o.optInt("duration_min"); set(v) { o.put("duration_min", v) }
        var intervalMs: Long get() = o.optLong("interval_ms", DEFAULT_INTERVAL_MS); set(v) { o.put("interval_ms", v) }
        var autoStarted: Boolean get() = o.optBoolean("auto_started"); set(v) { o.put("auto_started", v) }
        var reset: String get() = o.optString("reset", "none"); set(v) { o.put("reset", v) }
        var lastReport: String get() = o.optString("last_report"); set(v) { o.put("last_report", v) }
        var lastError: String get() = o.optString("last_error"); set(v) { o.put("last_error", v) }
        var suspendStart: Long get() = o.optLong("suspend_start", -1); set(v) { o.put("suspend_start", v) }
    }

    private val lock = Any()

    fun dir(c: Context) = File(c.filesDir, "batlog").apply { mkdirs() }
    private fun stateFile(c: Context) = File(dir(c), "state.json")
    fun samplesFile(c: Context) = File(dir(c), "samples.jsonl")
    fun wakeStartFile(c: Context) = File(dir(c), "wakeup_start.txt")

    fun state(c: Context): State = synchronized(lock) {
        try { State(JSONObject(stateFile(c).readText())) } catch (_: Throwable) { State() }
    }

    private fun save(c: Context, s: State) = synchronized(lock) { stateFile(c).writeText(s.o.toString()) }

    fun samples(c: Context): List<JSONObject> = try {
        samplesFile(c).readLines().filter { it.isNotBlank() }.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
    } catch (_: Throwable) { emptyList() }

    // ------------------------------------------------------------------ sampling

    fun sample(c0: Context, tag: String): JSONObject {
        val c = c0.applicationContext
        val o = JSONObject()
        o.put("tag", tag)
        o.put("t", System.currentTimeMillis())
        o.put("er", SystemClock.elapsedRealtime())
        o.put("up", SystemClock.uptimeMillis())
        try {
            val bi = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (bi != null) {
                val lvl = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                o.put("lvl", if (lvl >= 0) lvl * 100 / scale else -1)
                o.put("plug", bi.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0))
                o.put("st", bi.getIntExtra(BatteryManager.EXTRA_STATUS, 0))
                o.put("mv", bi.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0))
                o.put("temp", bi.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0)
            }
        } catch (_: Throwable) {}
        try {
            val bm = c.getSystemService(BatteryManager::class.java)
            o.put("cc", bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER))  // µAh
            o.put("cur", bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW))     // µA
            o.put("cur_avg", bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE))
        } catch (_: Throwable) {}
        try {
            val pm = c.getSystemService(PowerManager::class.java)
            o.put("scr", pm.isInteractive)
            o.put("doze", pm.isDeviceIdleMode)
            o.put("light_doze", pm.isDeviceLightIdleMode)
            o.put("saver", pm.isPowerSaveMode)
        } catch (_: Throwable) {}
        try { o.put("air", Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1) } catch (_: Throwable) {}
        try { o.put("wifi_on", c.getSystemService(WifiManager::class.java).isWifiEnabled) } catch (_: Throwable) {}
        try {
            val cm = c.getSystemService(ConnectivityManager::class.java)
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val net = when {
                caps == null -> "none"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                else -> "other"
            }
            o.put("net", net)
            if (net == "wifi" && caps != null && caps.signalStrength != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED)
                o.put("wifi_rssi", caps.signalStrength)
        } catch (_: Throwable) {}
        try {
            val tm = c.getSystemService(TelephonyManager::class.java)
            if (c.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                o.put("rat", ratName(tm.dataNetworkType))
                o.put("data", tm.dataState == TelephonyManager.DATA_CONNECTED)
            }
            tm.signalStrength?.let { o.put("sig", it.level) }
        } catch (_: Throwable) {}
        return o
    }

    fun ratName(t: Int): String = when (t) {
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> "none"
        TelephonyManager.NETWORK_TYPE_GPRS -> "gprs"; TelephonyManager.NETWORK_TYPE_EDGE -> "edge"
        TelephonyManager.NETWORK_TYPE_UMTS -> "umts"; TelephonyManager.NETWORK_TYPE_HSDPA -> "hsdpa"
        TelephonyManager.NETWORK_TYPE_HSUPA -> "hsupa"; TelephonyManager.NETWORK_TYPE_HSPA -> "hspa"
        TelephonyManager.NETWORK_TYPE_HSPAP -> "hspap"; TelephonyManager.NETWORK_TYPE_GSM -> "gsm"
        TelephonyManager.NETWORK_TYPE_LTE -> "lte"; TelephonyManager.NETWORK_TYPE_NR -> "nr"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "iwlan"; TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "td_scdma"
        else -> "type$t"
    }

    private fun appendSample(c: Context, s: JSONObject) = synchronized(lock) {
        samplesFile(c).appendText(s.toString() + "\n")
    }

    // ------------------------------------------------------------------ privileged helpers

    /**
     * Runs `dumpsys batterystats <args>`: as the app when it holds DUMP (checkin output also needs
     * INTERACT_ACROSS_USERS), else via su. Returns (output, how).
     */
    fun batterystats(c: Context, args: String, timeoutMs: Long = 60_000): Pair<String?, String> {
        val checkin = args.split(' ').contains("-c")
        fun valid(out: String?) = out != null && out.isNotBlank() && !out.contains("Permission Denial") &&
            !out.startsWith("Security exception") && (!checkin || out.contains(",l,bt,"))
        if (c.checkSelfPermission(android.Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED) {
            val out = try { Priv.execProcess(listOf("dumpsys", "batterystats") + args.split(' ').filter { it.isNotEmpty() }, timeoutMs, 32 shl 20) } catch (_: Throwable) { null }
            if (valid(out)) return out to "app (DUMP)"
        }
        val out = root("dumpsys batterystats $args", timeoutMs, 32 shl 20)
        if (valid(out)) return out to "root"
        return null to "none"
    }

    fun root(cmd: String, timeoutMs: Long = 20_000, maxBytes: Int = 8 shl 20): String? =
        try { Priv.execProcess(listOf("su", "-c", cmd), timeoutMs, maxBytes)?.takeIf { it.isNotEmpty() } } catch (_: Throwable) { null }

    /** Kernel wakeup sources from /sys/class/wakeup (root): `wakeupN/field:value` lines. */
    fun readWakeupSources(): String? =
        root("cd /sys/class/wakeup && grep -H . */name */wakeup_count */active_count */event_count */total_time_ms", 20_000)

    fun suspendCount(): Long {
        val p = "/sys/power/suspend_stats/success"
        val t = try { File(p).readText() } catch (_: Throwable) { root("cat $p", 5_000) }
        return t?.trim()?.toLongOrNull() ?: -1
    }

    // ------------------------------------------------------------------ control

    fun isPlugged(c: Context): Boolean =
        (c.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

    /** Starts now (on battery) or arms for unplug (when plugged). Returns a short status line. */
    fun startOrArm(c: Context, durationMin: Int, intervalMs: Long = DEFAULT_INTERVAL_MS): String {
        val st = state(c)
        if (st.mode == Mode.RECORDING || st.mode == Mode.STOPPING) return "already recording"
        st.durationMin = durationMin
        st.intervalMs = intervalMs.coerceIn(60_000L, 3_600_000L)
        if (isPlugged(c)) {
            st.mode = Mode.ARMED
            st.lastError = ""
            save(c, st)
            scheduleAlarm(c, SystemClock.elapsedRealtime() + ARM_POLL_MS)
            return "armed: starts when the charger is unplugged"
        }
        save(c, st)
        start(c, auto = false)
        return "recording"
    }

    fun disarm(c: Context) {
        val st = state(c)
        if (st.mode == Mode.ARMED) { st.mode = Mode.IDLE; save(c, st); cancelAlarm(c) }
    }

    /** Begins a recording (must be on battery). Resets batterystats when privileged. */
    private fun start(c: Context, auto: Boolean) {
        val st = state(c)
        synchronized(lock) { samplesFile(c).delete(); wakeStartFile(c).delete() }
        val s0 = sample(c, "start")
        // Reset so "since charged" == this recording. Privileged; recorded either way.
        val (out, how) = batterystats(c, "--reset", 30_000)
        st.reset = if (out != null) "$how: ${out.trim().lineSequence().firstOrNull().orEmpty().take(80)}" else "not possible (no root, no DUMP)"
        readWakeupSources()?.let { wakeStartFile(c).writeText(it) }
        st.suspendStart = suspendCount()
        st.mode = Mode.RECORDING
        st.autoStarted = auto
        st.startWall = s0.getLong("t")
        st.startElapsed = s0.getLong("er")
        st.lastError = ""
        save(c, st)
        appendSample(c, s0)
        scheduleNext(c, st)
        schedulePlugJob(c)
        Log.i(TAG, "recording started (auto=$auto, reset=${st.reset})")
    }

    private fun scheduleNext(c: Context, st: State) {
        var next = SystemClock.elapsedRealtime() + st.intervalMs
        if (st.durationMin > 0) next = minOf(next, st.startElapsed + st.durationMin * 60_000L)
        scheduleAlarm(c, next)
    }

    /** Alarm tick: armed → start at unplug; recording → sample, stop at plug-in or end of duration. */
    fun onAlarm(c: Context) {
        val st = state(c)
        when (st.mode) {
            Mode.ARMED -> if (isPlugged(c)) scheduleAlarm(c, SystemClock.elapsedRealtime() + ARM_POLL_MS) else start(c, auto = true)
            Mode.RECORDING -> {
                val now = SystemClock.elapsedRealtime()
                when {
                    isPlugged(c) -> stop(c, "charger plugged in")
                    st.durationMin > 0 && now >= st.startElapsed + st.durationMin * 60_000L - 5_000 -> stop(c, "duration reached (${st.durationMin} min)")
                    else -> { appendSample(c, sample(c, "tick")); scheduleNext(c, st) }
                }
            }
            else -> {}
        }
    }

    /** After a reboot alarms are gone: re-arm them. */
    fun onBoot(c: Context) {
        val st = state(c)
        when (st.mode) {
            Mode.ARMED -> scheduleAlarm(c, SystemClock.elapsedRealtime() + ARM_POLL_MS)
            Mode.RECORDING, Mode.STOPPING -> {
                // elapsedRealtime restarted; keep the wall-clock based end.
                if (st.durationMin > 0) {
                    val leftMs = st.startWall + st.durationMin * 60_000L - System.currentTimeMillis()
                    st.startElapsed = SystemClock.elapsedRealtime() + leftMs - st.durationMin * 60_000L
                }
                st.mode = Mode.RECORDING
                save(c, st)
                appendSample(c, sample(c, "boot"))
                scheduleNext(c, st)
                schedulePlugJob(c)
            }
            else -> {}
        }
    }

    /**
     * Ends the recording and writes the report. Heavy (su + dumpsys + analysis): call off the main thread.
     * Returns the report file, or null if nothing was recording.
     */
    fun stop(c: Context, why: String): File? {
        val st: State
        synchronized(lock) {
            st = state(c)
            if (st.mode != Mode.RECORDING) return null
            st.mode = Mode.STOPPING
            save(c, st)
        }
        cancelAlarm(c)
        cancelPlugJob(c)
        return try {
            val end = sample(c, "end")
            appendSample(c, end)
            val (checkin, how) = batterystats(c, "-c", 90_000)
            val wsEnd = readWakeupSources()
            val wsStart = try { wakeStartFile(c).readText() } catch (_: Throwable) { null }
            val json = BatAnalysis.build(
                c, st, samples(c), why, checkin, how, wsStart, wsEnd, st.suspendStart, suspendCount(),
            )
            val f = write(c, json)
            st.lastReport = f.path
            st.mode = Mode.IDLE
            save(c, st)
            f
        } catch (t: Throwable) {
            Log.e(TAG, "stop failed", t)
            st.lastError = "${t.javaClass.simpleName}: ${t.message}"
            st.mode = Mode.IDLE
            save(c, st)
            null
        }
    }

    /** Writes batlog-<stamp>.json/.txt and batlog-latest.* to /sdcard/hwtest (or Documents/hwtest) and internally. */
    private fun write(c: Context, json: JSONObject): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val text = BatAnalysis.toText(json)
        val js = json.toString(2)
        var main: File? = null
        for (d in listOf(Report.publicDir(), File(dir(c), "reports"))) {
            try {
                d.mkdirs()
                val f = File(d, "batlog-$stamp.json")
                f.writeText(js)
                File(d, "batlog-$stamp.txt").writeText(text)
                for ((n, body) in listOf("batlog-latest.json" to js, "batlog-latest.txt" to text)) {
                    try { File(d, n).apply { if (exists() && !canWrite()) delete() }.writeText(body) } catch (_: Throwable) {}
                }
                if (main == null) main = f
            } catch (_: Throwable) {}
        }
        return main ?: File(dir(c), "reports/batlog-latest.json")
    }

    // ------------------------------------------------------------------ alarms / jobs

    private fun alarmPi(c: Context): PendingIntent = PendingIntent.getBroadcast(
        c, 1, Intent(c, BatLogAlarm::class.java).setAction(ACTION_ALARM),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun scheduleAlarm(c: Context, atElapsed: Long) {
        val am = c.getSystemService(AlarmManager::class.java)
        try {
            if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsed, alarmPi(c))
            else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsed, alarmPi(c))
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsed, alarmPi(c))
        }
    }

    private fun cancelAlarm(c: Context) = c.getSystemService(AlarmManager::class.java).cancel(alarmPi(c))

    /** A job that runs as soon as the phone charges: ends the recording right at plug-in. */
    fun schedulePlugJob(c: Context) {
        val js = c.getSystemService(JobScheduler::class.java)
        js.schedule(
            JobInfo.Builder(JOB_PLUG, ComponentName(c, BatLogJob::class.java))
                .setRequiresCharging(true).setPersisted(true).build(),
        )
    }

    private fun cancelPlugJob(c: Context) = c.getSystemService(JobScheduler::class.java).cancel(JOB_PLUG)
}

/** Alarm + boot receiver (not exported). */
class BatLogAlarm : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pr = goAsync()
        Thread {
            try {
                if (intent.action == Intent.ACTION_BOOT_COMPLETED) BatLog.onBoot(app) else BatLog.onAlarm(app)
            } catch (t: Throwable) { Log.e("hwtest.batlog", "alarm", t) } finally { pr.finish() }
        }.start()
    }
}

/**
 * adb control (exported, sender must hold DUMP, i.e. adb shell):
 *   am broadcast -n dev.nyxian.hwtest/.batlog.BatLogCmd --es cmd start|stop|status|disarm [--ei minutes N] [--ei interval_s S]
 */
class BatLogCmd : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pr = goAsync()
        Thread {
            val out = try {
                when (intent.getStringExtra("cmd") ?: "status") {
                    "start", "arm" -> BatLog.startOrArm(app, intent.getIntExtra("minutes", 0), intent.getIntExtra("interval_s", 900) * 1000L)
                    "stop" -> BatLog.stop(app, "stopped from adb")?.path?.let { "report: $it" } ?: "not recording"
                    "disarm" -> { BatLog.disarm(app); "disarmed" }
                    "fastcharge" -> {
                        // Starts the fast charge check headless; the report lands in /sdcard/hwtest/fastcharge-latest.*
                        val noop = object : dev.nyxian.hwtest.fastcharge.FastCharge.Listener {
                            override fun onSample(s: dev.nyxian.hwtest.fastcharge.FastCharge.Sample, phase: String) {}
                            override fun onDone(r: dev.nyxian.hwtest.fastcharge.FastCharge.Result) {}
                        }
                        if (dev.nyxian.hwtest.fastcharge.FastCharge.start(app, noop) != null) "fastcharge started (about 60 s after plug-in)" else "fastcharge already running"
                    }
                    else -> status(app)
                }
            } catch (t: Throwable) { "error: ${t.javaClass.simpleName}: ${t.message}" }
            pr.resultCode = 0
            pr.resultData = out
            pr.finish()
        }.start()
    }

    private fun status(c: Context): String {
        val st = BatLog.state(c)
        val n = BatLog.samples(c).size
        return "mode=${st.mode} samples=$n started=${if (st.startWall > 0) Report.iso(st.startWall) else "-"} " +
            "duration_min=${st.durationMin} reset=${st.reset} last_report=${st.lastReport} ${if (st.lastError.isNotEmpty()) "error=" + st.lastError else ""}"
    }
}

class BatLogJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            try {
                if (BatLog.isPlugged(this)) BatLog.stop(applicationContext, "charger plugged in")
                else if (BatLog.state(this).mode == BatLog.Mode.RECORDING) BatLog.schedulePlugJob(applicationContext)
            } catch (_: Throwable) {}
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
