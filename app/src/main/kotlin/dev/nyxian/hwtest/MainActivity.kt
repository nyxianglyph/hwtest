package dev.nyxian.hwtest

import android.app.Activity
import android.app.UiAutomation
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import dev.nyxian.hwtest.checks.AudioChecks
import dev.nyxian.hwtest.checks.CameraChecks
import dev.nyxian.hwtest.checks.DeviceChecks
import dev.nyxian.hwtest.checks.LocationChecks
import dev.nyxian.hwtest.checks.NetChecks
import dev.nyxian.hwtest.checks.PrivChecks
import dev.nyxian.hwtest.checks.RadioChecks
import dev.nyxian.hwtest.checks.SensorChecks
import dev.nyxian.hwtest.checks.SystemChecks
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** State shared with [HwInstrumentation] (same process). */
object Global {
    @Volatile var ui: UiAutomation? = null
    @Volatile var done: CountDownLatch? = null
    @Volatile var summary: String = ""
    @Volatile var reportPath: String = ""
    @Volatile var fails: String = ""
    @Volatile var running = false

    fun allChecks(): List<CheckDef> =
        SystemChecks.all() + DeviceChecks.all() + NetChecks.all() + RadioChecks.all() + LocationChecks.all() +
            CameraChecks.all() + AudioChecks.all() + SensorChecks.all() + PrivChecks.all()
}

/** Dark palette (GitHub-dark like). */
internal object Pal {
    const val bg = 0xFF0D1117.toInt()
    const val surface = 0xFF161B22.toInt()
    const val surface2 = 0xFF21262D.toInt()
    const val stroke = 0xFF30363D.toInt()
    const val text = 0xFFE6EDF3.toInt()
    const val muted = 0xFF8B949E.toInt()
    const val accent = 0xFF2F81F7.toInt()
    const val pass = 0xFF3FB950.toInt()
    const val fail = 0xFFF85149.toInt()
    const val skip = 0xFF8B949E.toInt()
    const val user = 0xFFD29922.toInt()
    const val console = 0xFF010409.toInt()
    const val consoleText = 0xFFC9D1D9.toInt()
    const val consoleDim = 0xFF6E7681.toInt()
    const val aptGreen = 0xFF2EA043.toInt()

    fun of(s: Status?) = when (s) { Status.PASS -> pass; Status.FAIL -> fail; Status.NEEDS_USER -> user; else -> skip }
}

private val CATEGORIES = linkedMapOf(
    "wifi" to "Wi-Fi", "cell" to "Cellular", "bt" to "Bluetooth", "nfc" to "NFC", "location" to "Location",
    "camera" to "Cameras", "audio" to "Audio", "media" to "Audio", "sensors" to "Sensors", "sensor" to "Sensors",
    "display" to "Display", "biometrics" to "Biometrics", "vibrator" to "Vibrator",
    "battery" to "System", "storage" to "System", "ram" to "System", "cpu" to "System", "thermal" to "System",
    "usb" to "System", "ir" to "System", "drm" to "System", "keystore" to "System", "sys" to "System health",
)

class MainActivity : Activity() {

    private val h = Handler(Looper.getMainLooper())
    private lateinit var tierChip: TextView
    private lateinit var runBtn: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var promptView: TextView
    private lateinit var consoleScroll: ScrollView
    private lateinit var consoleView: TextView
    private lateinit var aptBar: TextView
    private lateinit var resultsScroll: ScrollView
    private lateinit var resultsBox: LinearLayout
    private lateinit var footer: TextView
    private lateinit var storageLine: TextView
    private lateinit var optionsBox: LinearLayout
    private lateinit var optHead: TextView
    private lateinit var tabConsole: TextView
    private lateinit var tabResults: TextView
    private val chips = LinkedHashMap<Status, TextView>()
    private val counts = HashMap<Status, Int>()
    private var filter: Status? = null
    private lateinit var swInteractive: Switch
    private lateinit var swDisruptive: Switch
    private lateinit var swMobile: Switch
    private lateinit var swBio: Switch

    private val prompts = LinkedHashMap<String, String>()
    private var pendingOpts: Options? = null

    // Console
    private val pending = ConcurrentLinkedQueue<Pair<String, Int>>()
    private val consoleBuf = SpannableStringBuilder()
    private val logFile = StringBuffer()
    private var runStart = 0L
    private var flushPosted = false
    @Volatile private var follow = true
    private val tsFmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    // Results
    private val catBoxes = LinkedHashMap<String, LinearLayout>()
    private val rows = ArrayList<Pair<Status, View>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.setBackgroundColor(Pal.bg)
        buildUi()
        val autorun = intent?.getBooleanExtra("autorun", false) == true || intent?.getStringExtra("autorun") == "true"
        if (!autorun) loadLast()
        if (consoleBuf.isEmpty() && pending.isEmpty())
            log("HW Test ready. Tap Run all, or: adb shell am instrument -w dev.nyxian.hwtest/.HwInstrumentation", Pal.consoleDim)
        handleIntent(intent)
    }

    /** Shows the last saved report (results + console log), e.g. after an adb run ended the process. */
    private fun loadLast() {
        try {
            val dir = listOf(Report.publicDir(), java.io.File(filesDir, "reports")).firstOrNull { java.io.File(it, "latest.json").canRead() } ?: return
            val js = org.json.JSONObject(java.io.File(dir, "latest.json").readText())
            val arr = js.getJSONArray("results")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val r = Result(o.getString("id"), o.optString("title"))
                r.status = Status.entries.firstOrNull { it.label == o.optString("status") } ?: Status.FAIL
                r.reason = o.optString("reason")
                r.durationMs = o.optLong("ms")
                o.optJSONObject("values")?.let { v -> for (k in v.keys()) r.values[k] = v.get(k).toString() }
                addRow(r)
            }
            val logF = java.io.File(dir, "latest.log")
            if (logF.canRead()) for (l in logF.readLines()) {
                val body = l.substringAfter(' ', l).trimStart()
                val c = when {
                    body.startsWith("✔") || body.startsWith("saved") || body.startsWith("privilege tier: r") || body.startsWith("privilege tier: s") -> Pal.pass
                    body.startsWith("✖") -> Pal.fail
                    body.startsWith("?") || body.startsWith(">>>") -> Pal.user
                    body.startsWith("▸") || body.startsWith("$") || body.startsWith("–") -> Pal.consoleDim
                    else -> Pal.consoleText
                }
                pending.add(l to c)
            }
            h.post { flushConsole() }
            val sum = js.getJSONObject("summary")
            val sumText = Status.entries.joinToString("  ") { "${it.label} ${sum.optInt(it.label)}" }
            progressText.text = "Last run ${js.optString("started").take(16).replace('T', ' ')} · ${js.opt("duration_s")} s"
            setApt(1, 1, "last run")
            val tier = js.optJSONObject("privilege")?.optString("tier") ?: "app"
            tierChip.text = tier.uppercase()
            tierChip.setTextColor(when (tier) { "root" -> Pal.pass; "shell" -> Pal.accent; else -> Pal.muted })
            footer.text = "Last report: ${dir.path.replace(Environment.getExternalStorageDirectory().path, "/sdcard")}/latest.{json,txt,log}  ·  $sumText"
            runBtn.text = "Run again"
            setOptionsOpen(false)
        } catch (t: Throwable) { android.util.Log.w("hwtest", "loadLast failed", t) }
    }

    override fun onResume() {
        super.onResume()
        updateStorageLine()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // ---------------------------------------------------------------- UI building

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float) = v * resources.displayMetrics.density

    private fun rounded(color: Int, r: Float = 14f, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dpf(r); if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun tv(size: Float, color: Int = Pal.text, bold: Boolean = false, mono: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(color)
        typeface = when { mono && bold -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); mono -> Typeface.MONOSPACE; bold -> Typeface.DEFAULT_BOLD; else -> Typeface.DEFAULT }
    }

    private fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, hgt: Int = ViewGroup.LayoutParams.WRAP_CONTENT, top: Int = 0) =
        LinearLayout.LayoutParams(w, hgt).apply { topMargin = dp(top) }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Pal.bg) }
        root.setOnApplyWindowInsetsListener { v, ins ->
            val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left + dp(14), b.top + dp(10), b.right + dp(14), b.bottom + dp(8)); ins
        }

        // Header
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(tv(24f, bold = true).apply { text = "HW Test" })
        titles.addView(tv(12f, Pal.muted).apply {
            text = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · ${android.os.Build.DEVICE} · Android ${android.os.Build.VERSION.RELEASE}\n${android.os.Build.DISPLAY}"
        })
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tierChip = tv(12f, Pal.muted, bold = true).apply {
            text = if (Global.ui != null) "SHELL" else "APP"
            setPadding(dp(10), dp(4), dp(10), dp(4)); background = rounded(Pal.surface2, 20f, Pal.stroke)
        }
        header.addView(tierChip)
        root.addView(header)

        // Options card (collapsible)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(Pal.surface, 14f, Pal.stroke); setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        optHead = tv(14f, Pal.text, bold = true).apply { text = "Options  ▾" }
        card.addView(optHead)
        optionsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun sw(label: String, on: Boolean) = Switch(this).apply {
            text = label; isChecked = on; setTextColor(Pal.text); textSize = 13.5f
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Pal.accent, Pal.muted))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(0x882F81F7.toInt(), Pal.stroke))
            setPadding(0, dp(4), 0, dp(4))
        }
        swInteractive = sw("Interactive steps (NFC tag, cover sensors)", true)
        swDisruptive = sw("Bluetooth / Wi-Fi off-on cycle (shell or root)", true)
        swMobile = sw("Mobile data test (~1 MB)", true)
        swBio = sw("Biometric authenticate prompt", false)
        listOf(swInteractive, swDisruptive, swMobile, swBio).forEach { optionsBox.addView(it) }
        storageLine = tv(12f, Pal.muted).apply { setPadding(0, dp(6), 0, 0) }
        optionsBox.addView(storageLine)
        card.addView(optionsBox)
        optHead.setOnClickListener { setOptionsOpen(optionsBox.visibility != View.VISIBLE) }
        root.addView(card, lp(top = 12))

        // Run button
        runBtn = tv(17f, Color.WHITE, bold = true).apply {
            text = "Run all"; gravity = Gravity.CENTER; background = rounded(Pal.accent, 14f)
            isClickable = true; setOnClickListener { startRun(optsFromUi()) }
        }
        val runRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        runRow.addView(runBtn, LinearLayout.LayoutParams(0, dp(54), 1f))
        runRow.addView(tv(13.5f, Pal.text, bold = true).apply {
            text = "Battery\nlog ›"; gravity = Gravity.CENTER; background = rounded(Pal.surface2, 14f, Pal.stroke); isClickable = true
            setOnClickListener { startActivity(Intent(this@MainActivity, dev.nyxian.hwtest.batlog.BatLogActivity::class.java)) }
        }, LinearLayout.LayoutParams(dp(84), dp(54)).apply { leftMargin = dp(8) })
        runRow.addView(tv(13.5f, Pal.text, bold = true).apply {
            text = "Fast\ncharge ›"; gravity = Gravity.CENTER; background = rounded(Pal.surface2, 14f, Pal.stroke); isClickable = true
            setOnClickListener { startActivity(Intent(this@MainActivity, dev.nyxian.hwtest.fastcharge.FastChargeActivity::class.java)) }
        }, LinearLayout.LayoutParams(dp(84), dp(54)).apply { leftMargin = dp(8) })
        root.addView(runRow, lp(top = 12))

        // Progress
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
            progressTintList = ColorStateList.valueOf(Pal.accent); progressBackgroundTintList = ColorStateList.valueOf(Pal.surface2)
        }
        root.addView(progressBar, lp(hgt = dp(6), top = 10))
        progressText = tv(12f, Pal.muted).apply { text = "Idle" }
        root.addView(progressText, lp(top = 4))

        // Status chips (also filters)
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (s in Status.entries) {
            val c = tv(12.5f, Pal.of(s), bold = true).apply {
                gravity = Gravity.CENTER; setPadding(dp(6), dp(7), dp(6), dp(7)); background = rounded(Pal.surface, 10f, Pal.stroke)
                setOnClickListener { filter = if (filter == s) null else s; applyFilter(); showTab(results = true) }
            }
            chips[s] = c
            chipRow.addView(c, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (s != Status.PASS) leftMargin = dp(6) })
        }
        updateChips()
        root.addView(chipRow, lp(top = 10))

        // User prompt
        promptView = tv(16f, Color.BLACK, bold = true).apply {
            background = rounded(Pal.user, 12f); setPadding(dp(14), dp(12), dp(14), dp(12)); visibility = View.GONE; gravity = Gravity.CENTER
        }
        root.addView(promptView, lp(top = 10))

        // Tabs
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = rounded(Pal.surface, 12f, Pal.stroke); setPadding(dp(3), dp(3), dp(3), dp(3)) }
        tabConsole = tv(13.5f, bold = true).apply { text = "Console"; gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(8)); setOnClickListener { showTab(results = false) } }
        tabResults = tv(13.5f, bold = true).apply { text = "Results"; gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(8)); setOnClickListener { showTab(results = true) } }
        tabs.addView(tabConsole, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabs.addView(tabResults, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(tabs, lp(top = 10))

        // Content
        val content = FrameLayout(this)
        val consoleBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(Pal.console, 12f, Pal.stroke); clipToOutline = true }
        consoleView = tv(11f, Pal.consoleText, mono = true).apply { setPadding(dp(10), dp(8), dp(10), dp(8)); setTextIsSelectable(true); setLineSpacing(0f, 1.08f) }
        consoleScroll = ScrollView(this).apply { addView(consoleView); isFillViewport = true; isVerticalScrollBarEnabled = true }
        // Follow the tail unless the user scrolled up; scrolling back to the bottom resumes following.
        consoleScroll.setOnScrollChangeListener { v, _, _, _, _ -> follow = !v.canScrollVertically(1) }
        consoleBox.addView(consoleScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        aptBar = tv(11f, Pal.consoleText, mono = true).apply { setPadding(dp(10), dp(5), dp(10), dp(6)); setBackgroundColor(0xFF0B0F14.toInt()) }
        consoleBox.addView(aptBar)
        content.addView(consoleBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(12)) }
        resultsScroll = ScrollView(this).apply { addView(resultsBox); visibility = View.GONE }
        content.addView(resultsScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })

        footer = tv(11.5f, Pal.muted).apply { setPadding(dp(2), dp(6), dp(2), 0); setTextIsSelectable(true) }
        root.addView(footer)

        setContentView(root)
        setApt(0, 0, "")
        showTab(results = false)
        updateStorageLine()
    }

    private fun setOptionsOpen(open: Boolean) {
        optionsBox.visibility = if (open) View.VISIBLE else View.GONE
        optHead.text = if (open) "Options  ▾" else "Options  ▸"
    }

    private fun showTab(results: Boolean) {
        resultsScroll.visibility = if (results) View.VISIBLE else View.GONE
        (consoleScroll.parent as View).visibility = if (results) View.GONE else View.VISIBLE
        tabResults.background = if (results) rounded(Pal.surface2, 10f) else null
        tabConsole.background = if (!results) rounded(Pal.surface2, 10f) else null
        tabResults.setTextColor(if (results) Pal.text else Pal.muted)
        tabConsole.setTextColor(if (!results) Pal.text else Pal.muted)
    }

    private fun updateStorageLine() {
        if (!::storageLine.isInitialized) return
        val dir = Report.publicDir().path.replace(Environment.getExternalStorageDirectory().path, "/sdcard")
        if (Environment.isExternalStorageManager()) {
            storageLine.text = "Reports + log: $dir"
            storageLine.setOnClickListener(null)
        } else {
            val sb = SpannableStringBuilder("Reports + log: $dir   ")
            val start = sb.length
            sb.append("Use /sdcard/hwtest ›")
            sb.setSpan(ForegroundColorSpan(Pal.accent), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            storageLine.text = sb
            storageLine.setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: Throwable) {}
            }
        }
    }

    private fun updateChips() {
        for ((s, c) in chips) {
            c.text = "${counts[s] ?: 0}\n${s.label}"
            c.background = if (filter == s) rounded(Pal.surface2, 10f, Pal.of(s)) else rounded(Pal.surface, 10f, Pal.stroke)
        }
    }

    private fun setApt(done: Int, total: Int, current: String) {
        val pct = if (total > 0) done * 100 / total else 0
        val cells = 28
        val fill = cells * pct / 100
        val sb = SpannableStringBuilder()
        val head = String.format(Locale.ROOT, "Progress: [%3d%%]", pct)
        sb.append(head)
        sb.setSpan(BackgroundColorSpan(Pal.aptGreen), 0, head.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(ForegroundColorSpan(Color.BLACK), 0, head.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append(" [").append("#".repeat(fill)).append(".".repeat(cells - fill)).append("]")
        if (current.isNotEmpty()) {
            val s0 = sb.length
            sb.append("  ").append(current)
            sb.setSpan(ForegroundColorSpan(Pal.consoleDim), s0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        aptBar.text = sb
        progressBar.progress = pct
    }

    // ---------------------------------------------------------------- console

    private fun clock(): String {
        if (runStart == 0L) return tsFmt.format(Date())
        val s = (SystemClock.elapsedRealtime() - runStart) / 1000
        return String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60)
    }

    /** Thread-safe: queues a console line (flushed on the UI thread every 80 ms). */
    private fun log(line: String, color: Int = Pal.consoleText) {
        val l = "${clock()} $line"
        logFile.append(tsFmt.format(Date()) + " " + line + "\n")
        pending.add(l to color)
        synchronized(this) {
            if (!flushPosted) { flushPosted = true; h.postDelayed({ flushConsole() }, 80) }
        }
    }

    private fun flushConsole() {
        synchronized(this) { flushPosted = false }
        while (true) {
            val (l, c) = pending.poll() ?: break
            val s0 = consoleBuf.length
            consoleBuf.append(l).append('\n')
            consoleBuf.setSpan(ForegroundColorSpan(Pal.consoleDim), s0, s0 + minOf(5, l.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (c != Pal.consoleText) consoleBuf.setSpan(ForegroundColorSpan(c), s0 + minOf(6, l.length), consoleBuf.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        // Keep the view light: trim to the last ~200 kB.
        if (consoleBuf.length > 200_000) consoleBuf.delete(0, consoleBuf.length - 150_000)
        consoleView.text = consoleBuf
        if (follow) consoleScroll.post { consoleScroll.scrollTo(0, maxOf(0, consoleView.height - consoleScroll.height)) }
    }

    private fun sym(s: Status?) = when (s) { Status.PASS -> "✔"; Status.FAIL -> "✖"; Status.NEEDS_USER -> "?"; else -> "–" }

    private fun shortValues(r: Result, n: Int = 4, max: Int = 110): String {
        val t = synchronized(r.values) { r.values.entries.take(n).joinToString("  ") { "${it.key}=${Report.valueText(it.value)}" } }
        return Redact.text(if (t.length > max) t.take(max - 1) + "…" else t)
    }

    // ---------------------------------------------------------------- results list

    private fun categoryOf(id: String): String = CATEGORIES[id.substringBefore('.')] ?: "Other"

    private fun catBox(cat: String): LinearLayout = catBoxes.getOrPut(cat) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(Pal.surface, 14f, Pal.stroke); setPadding(dp(12), dp(8), dp(12), dp(8)) }
        box.addView(tv(13f, Pal.muted, bold = true).apply { text = cat.uppercase(); letterSpacing = 0.08f; setPadding(0, dp(2), 0, dp(4)) })
        resultsBox.addView(box, lp(top = 10))
        box
    }

    private fun addRow(r: Result) {
        val st = r.status ?: Status.FAIL
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(7), 0, dp(7)) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val pill = tv(10.5f, Color.BLACK, bold = true).apply {
            text = if (st == Status.NEEDS_USER) "USER" else st.label
            gravity = Gravity.CENTER; minWidth = dp(46); setPadding(dp(6), dp(2), dp(6), dp(2)); background = rounded(Pal.of(st), 6f)
        }
        top.addView(pill)
        val name = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
        name.addView(tv(14f, bold = true).apply { text = r.title })
        name.addView(tv(11f, Pal.muted, mono = true).apply { text = r.id + if (r.durationMs > 0) "  ·  ${String.format(Locale.ROOT, "%.1f", r.durationMs / 1000.0)} s" else "" })
        top.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(top)
        if (r.reason.isNotEmpty()) row.addView(tv(12.5f, Pal.of(st)).apply { text = Redact.text(r.reason); setPadding(dp(56), dp(2), 0, 0) })
        val vals = synchronized(r.values) { r.values.entries.joinToString("\n") { "${it.key} = ${Report.valueText(it.value)}" } }
        if (vals.isNotEmpty()) {
            val detail = tv(11f, Pal.consoleText, mono = true).apply {
                text = Redact.text(vals); visibility = View.GONE; setTextIsSelectable(true)
                background = rounded(Pal.console, 8f); setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            row.addView(detail, lp(top = 6))
            val hint = tv(11.5f, Pal.muted).apply { text = shortValues(r, 3, 80); setPadding(dp(56), dp(2), 0, 0) }
            row.addView(hint)
            row.setOnClickListener {
                val open = detail.visibility != View.VISIBLE
                detail.visibility = if (open) View.VISIBLE else View.GONE
                hint.visibility = if (open) View.GONE else View.VISIBLE
            }
        }
        catBox(categoryOf(r.id)).addView(row)
        rows += st to row
        counts[st] = (counts[st] ?: 0) + 1
        row.visibility = if (filter == null || filter == st) View.VISIBLE else View.GONE
        updateChips()
    }

    private fun applyFilter() {
        for ((s, v) in rows) v.visibility = if (filter == null || filter == s) View.VISIBLE else View.GONE
        for (box in catBoxes.values) {
            val any = (1 until box.childCount).any { box.getChildAt(it).visibility == View.VISIBLE }
            box.visibility = if (any) View.VISIBLE else View.GONE
        }
        updateChips()
    }

    // ---------------------------------------------------------------- run control

    private fun optsFromUi() = Options(
        interactive = swInteractive.isChecked, disruptive = swDisruptive.isChecked,
        mobileData = swMobile.isChecked, biometricPrompt = swBio.isChecked,
    )

    private fun handleIntent(i: Intent?) {
        if (i?.getBooleanExtra("autorun", false) != true && i?.getStringExtra("autorun") != "true") return
        @Suppress("DEPRECATION")
        fun b(k: String, d: Boolean): Boolean = i.extras?.get(k)?.toString()?.toBooleanStrictOrNull() ?: d
        fun set(k: String) = i.getStringExtra(k)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        @Suppress("DEPRECATION")
        val o = Options(
            interactive = b("interactive", true), disruptive = b("disruptive", true), mobileData = b("mobile_data", true),
            biometricPrompt = b("biometric", false), only = set("only"), skip = set("skip"),
            userTimeoutMs = (i.extras?.get("user_timeout")?.toString()?.toLongOrNull() ?: 25L) * 1000,
        )
        swInteractive.isChecked = o.interactive; swDisruptive.isChecked = o.disruptive; swMobile.isChecked = o.mobileData; swBio.isChecked = o.biometricPrompt
        i.removeExtra("autorun")
        startRun(o)
    }

    private val perms = arrayOf(
        android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION,
        android.Manifest.permission.CAMERA, android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.READ_PHONE_STATE,
        android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.NEARBY_WIFI_DEVICES,
        android.Manifest.permission.BODY_SENSORS, android.Manifest.permission.ACTIVITY_RECOGNITION,
    )

    private fun startRun(o: Options) {
        if (Global.running) return
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty() && Global.ui == null) {
            pendingOpts = o
            requestPermissions(missing.toTypedArray(), 1)
            return
        }
        begin(o)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        val o = pendingOpts ?: return
        pendingOpts = null
        begin(o) // denied permissions make their checks SKIP
    }

    private fun begin(o: Options) {
        follow = true
        Global.running = true
        runBtn.isEnabled = false
        runBtn.text = "Running…"
        runBtn.background = rounded(Pal.surface2, 14f, Pal.stroke)
        setOptionsOpen(false)
        resultsBox.removeAllViews(); catBoxes.clear(); rows.clear(); counts.clear(); filter = null
        consoleBuf.clear(); logFile.setLength(0)
        footer.text = ""
        updateChips()
        showTab(results = false)
        runStart = SystemClock.elapsedRealtime()
        Thread({ runAll(o) }, "hwtest-runner").start()
    }

    private val hooks = object : UiHooks {
        override fun prompt(key: String, text: String?) {
            if (text != null) log(">>> ACTION: $text", Pal.user)
            runOnUiThread {
                if (text == null) prompts.remove(key) else prompts[key] = text
                promptView.text = prompts.values.joinToString("\n")
                promptView.visibility = if (prompts.isEmpty()) View.GONE else View.VISIBLE
            }
        }
        override fun progress(text: String) {}
        override fun log(line: String) = this@MainActivity.log(line, Pal.consoleDim)
        override fun <T> onUi(block: (Activity) -> T): T {
            if (Looper.myLooper() == Looper.getMainLooper()) return block(this@MainActivity)
            val res = AtomicReference<Any?>(); val err = AtomicReference<Throwable?>()
            val l = CountDownLatch(1)
            runOnUiThread { try { res.set(block(this@MainActivity)) } catch (t: Throwable) { err.set(t) } finally { l.countDown() } }
            if (!l.await(10, TimeUnit.SECONDS)) throw IllegalStateException("UI thread busy")
            err.get()?.let { throw it }
            @Suppress("UNCHECKED_CAST") return res.get() as T
        }
    }

    private val active = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    private val runListener = object : RunListener {
        override fun started(def: CheckDef, n: Int, total: Int) {
            active += def.id
            log(String.format(Locale.ROOT, "▸ [%2d/%d] %s · %s", n, total, def.id, def.title), Pal.consoleDim)
        }

        override fun finished(def: CheckDef, results: List<Result>, ms: Long, done: Int, total: Int) {
            active -= def.id
            for (r in results) {
                val st = r.status
                val main = r.id == def.id
                val head = if (main) String.format(Locale.ROOT, "%s %-4s %s (%.1fs)", sym(st), if (st == Status.NEEDS_USER) "USER" else st?.label, r.id, ms / 1000.0)
                           else String.format(Locale.ROOT, "  └ %s %-4s %s", sym(st), if (st == Status.NEEDS_USER) "USER" else st?.label, r.id)
                log(head, Pal.of(st).let { if (st == Status.PASS && !main) 0xFF7EE787.toInt() else it })
                if (r.reason.isNotEmpty()) log("    ${r.reason}", Pal.of(st))
                val v = shortValues(r)
                if (v.isNotEmpty() && (main || st != Status.PASS)) log("    $v", Pal.consoleDim)
            }
            val cur = synchronized(active) { active.firstOrNull().orEmpty() }
            runOnUiThread {
                results.forEach { addRow(it) }
                setApt(done, total, cur)
                progressText.text = "$done / $total checks" + if (cur.isNotEmpty()) "  ·  $cur" else ""
            }
        }
    }

    private fun runAll(o: Options) {
        try { runAllInner(o) } catch (t: Throwable) {
            android.util.Log.e("hwtest", "run failed", t)
            log("ERROR ${t.javaClass.simpleName}: ${t.message}", Pal.fail)
            Global.summary = "ERROR ${t.javaClass.simpleName}: ${t.message}"
            runOnUiThread { finishUi(Global.summary, null) }
            Global.running = false
            Global.done?.countDown()
        }
    }

    private fun runAllInner(o: Options) {
        val started = System.currentTimeMillis()
        val t0 = SystemClock.elapsedRealtime()
        log("HW Test ${versionName()} — ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (${android.os.Build.DEVICE}), Android ${android.os.Build.VERSION.RELEASE}", Pal.text)
        log("build ${android.os.Build.DISPLAY}  kernel ${System.getProperty("os.version")}", Pal.consoleDim)
        log("options: interactive=${o.interactive} disruptive=${o.disruptive} mobile_data=${o.mobileData} biometric=${o.biometricPrompt}" +
            (if (o.only.isNotEmpty()) " only=${o.only}" else "") + (if (o.skip.isNotEmpty()) " skip=${o.skip}" else ""), Pal.consoleDim)
        val priv = Priv(Global.ui) { l -> log(Redact.text(l), Pal.consoleDim) }
        log("probing su (grant HW Test in KernelSU/Magisk for the root tier)…", Pal.consoleDim)
        priv.probeRoot()
        log("privilege tier: ${priv.tier}" + if (priv.tier == "none") " (root/system checks will SKIP)" else "", if (priv.any) Pal.pass else Pal.user)
        runOnUiThread {
            tierChip.text = priv.tier.uppercase()
            tierChip.setTextColor(when (priv.tier) { "root" -> Pal.pass; "shell" -> Pal.accent; else -> Pal.muted })
        }
        if (priv.any) for (p in listOf("ro.serialno", "ro.boot.serialno")) Redact.addSecret(priv.run("getprop $p", 5_000))
        val ctx = Ctx(applicationContext, hooks, o, priv)
        val runner = Runner(ctx, runListener)
        val results = try { runner.run(Global.allChecks()) } catch (t: Throwable) {
            runner.all.toList() + Result("runner", "Runner").also { it.fail("${t.javaClass.simpleName}: ${t.message}") }
        }
        val json = Report.toJson(ctx, results, started, SystemClock.elapsedRealtime() - t0, runner.restoreLog, versionName())
        ctx.cbThread.quitSafely()
        val sum = json.getJSONObject("summary")
        val sumText = Status.entries.joinToString("  ") { "${it.label} ${sum.optInt(it.label)}" }
        val fails = results.filter { it.status == Status.FAIL }
        log("", Pal.consoleText)
        log("──────── summary ────────", Pal.text)
        log("$sumText   (${json.get("duration_s")} s)", Pal.text)
        fun cut(t: String) = if (t.length > 160) t.take(159) + "…" else t
        for (f in fails) log("✖ ${f.id}: ${cut(f.reason)}", Pal.fail)
        for (u in results.filter { it.status == Status.NEEDS_USER }) log("? ${u.id}: ${cut(u.reason)}", Pal.user)
        val file = Report.write(applicationContext, json, logFile.toString())
        val shown = file.path.replace(Environment.getExternalStorageDirectory().path, "/sdcard")
        log("saved ${shown.removeSuffix(".json")}.{json,txt,log}", Pal.pass)
        // Re-write the log so it includes the "saved" line.
        try { java.io.File(file.path.removeSuffix(".json") + ".log").writeText(logFile.toString()); java.io.File(file.parentFile, "latest.log").writeText(logFile.toString()) } catch (_: Throwable) {}
        Global.summary = sumText
        Global.fails = fails.joinToString(",") { it.id }
        Global.reportPath = file.path
        runOnUiThread { finishUi(sumText, shown) }
        Global.running = false
        Global.done?.countDown()
    }

    private fun finishUi(sum: String, path: String?) {
        runBtn.isEnabled = true
        runBtn.text = "Run again"
        runBtn.background = rounded(Pal.accent, 14f)
        prompts.clear(); promptView.visibility = View.GONE
        progressText.text = "Done · $sum"
        setApt(1, 1, "done")
        footer.text = if (path != null) "Saved: $path  (+ .txt, .log)" else sum
    }

    private fun versionName(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (_: Throwable) { "?" }
}
