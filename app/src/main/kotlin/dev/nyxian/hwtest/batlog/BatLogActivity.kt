package dev.nyxian.hwtest.batlog

import android.app.Activity
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.nyxian.hwtest.Pal
import dev.nyxian.hwtest.Report
import java.io.File
import java.util.Locale

/** Battery log screen: start / arm / stop, live status and the last report. */
class BatLogActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var modeView: TextView
    private lateinit var detail: TextView
    private lateinit var action: TextView
    private lateinit var report: TextView
    private val durChips = ArrayList<Pair<Int, TextView>>()
    private var durationMin = 0
    @Volatile private var busy = false

    private val tick = object : Runnable {
        override fun run() { refresh(); h.postDelayed(this, 3_000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(Pal.bg)
        durationMin = BatLog.state(this).durationMin
        buildUi()
        loadReport()
    }

    override fun onResume() { super.onResume(); h.post(tick) }
    override fun onPause() { super.onPause(); h.removeCallbacks(tick) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, r: Float = 14f, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = r * resources.displayMetrics.density; if (stroke != null) setStroke(dp(1), stroke)
    }
    private fun tv(size: Float, color: Int = Pal.text, bold: Boolean = false, mono: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(color)
        typeface = when { mono -> Typeface.MONOSPACE; bold -> Typeface.DEFAULT_BOLD; else -> Typeface.DEFAULT }
    }
    private fun lp(top: Int = 0, hgt: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, hgt).apply { topMargin = dp(top) }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Pal.bg) }
        root.setOnApplyWindowInsetsListener { v, ins ->
            val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left + dp(14), b.top + dp(10), b.right + dp(14), b.bottom + dp(8)); ins
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(tv(15f, Pal.accent, bold = true).apply { text = "‹ HW Test"; setPadding(0, dp(4), dp(14), dp(4)); setOnClickListener { finish() } })
        head.addView(tv(22f, bold = true).apply { text = "Battery log" })
        root.addView(head)

        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(Pal.surface, 14f, Pal.stroke); setPadding(dp(14), dp(12), dp(14), dp(12)) }
        modeView = tv(17f, bold = true)
        detail = tv(12.5f, Pal.muted).apply { setPadding(0, dp(4), 0, 0); setLineSpacing(0f, 1.15f) }
        card.addView(modeView); card.addView(detail)
        root.addView(card, lp(top = 12))

        root.addView(tv(12f, Pal.muted).apply { text = "Stop after"; setPadding(dp(2), 0, 0, 0) }, lp(top = 12))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((min, label) in listOf(0 to "Plug-in", 30 to "30 min", 60 to "1 h", 480 to "8 h", 600 to "10 h")) {
            val c = tv(13f, Pal.text, bold = true).apply {
                text = label; gravity = Gravity.CENTER; setPadding(dp(4), dp(8), dp(4), dp(8))
                setOnClickListener { durationMin = min; paintChips() }
            }
            durChips += min to c
            row.addView(c, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (min != 0) leftMargin = dp(6) })
        }
        root.addView(row, lp(top = 4))
        paintChips()

        action = tv(17f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER; background = rounded(Pal.accent, 14f); isClickable = true
            setOnClickListener { onAction() }
        }
        root.addView(action, lp(top = 12, hgt = dp(54)))

        root.addView(tv(11.5f, Pal.muted).apply {
            text = "Charge, unplug, leave the phone. A sample every 15 min (no wake lock), batterystats is reset at start and read at the end " +
                "(root or DUMP). Ends at plug-in or the set time. Report: " +
                Report.publicDir().path.replace(Environment.getExternalStorageDirectory().path, "/sdcard") + "/batlog-latest.{txt,json}"
            setPadding(dp(2), dp(8), dp(2), 0)
        })

        report = tv(10.5f, Pal.consoleText, mono = true).apply { setPadding(dp(10), dp(8), dp(10), dp(8)); setTextIsSelectable(true); setHorizontallyScrolling(true) }
        val hs = HorizontalScrollView(this).apply { addView(report) }
        val sv = ScrollView(this).apply { addView(hs); background = rounded(Pal.console, 12f, Pal.stroke); isFillViewport = true }
        root.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) })
        setContentView(root)
    }

    private fun paintChips() {
        for ((m, c) in durChips) {
            c.background = if (m == durationMin) rounded(Pal.surface2, 10f, Pal.accent) else rounded(Pal.surface, 10f, Pal.stroke)
            c.setTextColor(if (m == durationMin) Pal.text else Pal.muted)
        }
    }

    private fun onAction() {
        if (busy) return
        val st = BatLog.state(this)
        when (st.mode) {
            BatLog.Mode.RECORDING -> {
                busy = true
                refresh()
                Thread {
                    BatLog.stop(applicationContext, "stopped by user")
                    busy = false
                    h.post { refresh(); loadReport() }
                }.start()
            }
            BatLog.Mode.ARMED -> { BatLog.disarm(this); refresh() }
            BatLog.Mode.STOPPING -> {}
            BatLog.Mode.IDLE -> {
                busy = true
                Thread {
                    BatLog.startOrArm(applicationContext, durationMin)
                    busy = false
                    h.post { refresh() }
                }.start()
            }
        }
        refresh()
    }

    private fun refresh() {
        val st = BatLog.state(this)
        val bi = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = (bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val lvl = bi?.let { it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / it.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1) } ?: -1
        val ccNow = try { getSystemService(BatteryManager::class.java).getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) } catch (_: Throwable) { -1L }
        val lines = ArrayList<String>()
        when {
            busy && st.mode == BatLog.Mode.RECORDING || st.mode == BatLog.Mode.STOPPING -> {
                modeView.text = "Analysing…"; modeView.setTextColor(Pal.user)
                action.text = "Reading batterystats…"; action.alpha = 0.5f
            }
            st.mode == BatLog.Mode.RECORDING -> {
                modeView.text = "● Recording"; modeView.setTextColor(Pal.fail)
                val samples = BatLog.samples(this)
                val first = samples.firstOrNull()
                val el = System.currentTimeMillis() - st.startWall
                lines += "Since ${Report.iso(st.startWall).substring(11, 16)} (${BatAnalysis.dur(el)}), ${samples.size} samples" +
                    if (st.durationMin > 0) ", stops after ${BatAnalysis.dur(st.durationMin * 60_000L)}" else ", stops at plug-in"
                if (first != null && ccNow > 0 && first.optLong("cc") > 0) {
                    val mah = (first.optLong("cc") - ccNow) / 1000.0
                    lines += String.format(Locale.ROOT, "Battery %d%% → %d%%, %.0f mAh used, %.1f mA average", first.optInt("lvl"), lvl, mah, mah / (el / 3_600_000.0).coerceAtLeast(1e-3))
                }
                lines += "batterystats reset: ${st.reset}"
                action.text = "Stop and analyse"; action.alpha = 1f; action.background = rounded(Pal.fail, 14f)
            }
            st.mode == BatLog.Mode.ARMED -> {
                modeView.text = "Armed — starts at unplug"; modeView.setTextColor(Pal.user)
                lines += "Battery $lvl%, ${if (plugged) "charging" else "unplugged (starting…)"}"
                lines += "Checks the charger once a minute while plugged."
                action.text = "Cancel"; action.alpha = 1f; action.background = rounded(Pal.surface2, 14f, Pal.stroke)
            }
            else -> {
                modeView.text = "Idle"; modeView.setTextColor(Pal.text)
                lines += "Battery $lvl%, ${if (plugged) "charging" else "on battery"}"
                if (st.lastError.isNotEmpty()) lines += "Last error: ${st.lastError}"
                action.text = if (plugged) "Start when unplugged" else "Start recording"
                action.alpha = 1f; action.background = rounded(Pal.accent, 14f)
            }
        }
        detail.text = lines.joinToString("\n")
    }

    private fun loadReport() {
        val f = listOf(File(Report.publicDir(), "batlog-latest.txt"), File(BatLog.dir(this), "reports/batlog-latest.txt")).firstOrNull { it.canRead() }
        report.text = f?.readText() ?: "No battery log yet."
    }
}
