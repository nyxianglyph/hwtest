package dev.nyxian.hwtest.fastcharge

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.nyxian.hwtest.Pal
import dev.nyxian.hwtest.Report
import dev.nyxian.hwtest.ShareProvider
import java.io.File

/** Fast charge check: one tap, 60 s of samples after plug-in, verdict + report + share. */
class FastChargeActivity : Activity(), FastCharge.Listener {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var verdict: TextView
    private lateinit var detail: TextView
    private lateinit var live: TextView
    private lateinit var progress: ProgressBar
    private lateinit var action: TextView
    private lateinit var share: TextView
    private lateinit var report: TextView
    private var sign = 0
    private var plugT = -1L
    private var lastFile: File? = null
    private var lastVerdict = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(Pal.bg)
        buildUi()
        val r = FastCharge.running
        if (r != null) { r.listener = this; setRunning(true) } else showIdle()
    }

    override fun onDestroy() {
        super.onDestroy()
        h.removeCallbacksAndMessages(null)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, r: Float = 14f, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = r * resources.displayMetrics.density; if (stroke != null) setStroke(dp(1), stroke)
    }
    private fun tv(size: Float, color: Int = Pal.text, bold: Boolean = false, mono: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(color)
        typeface = when { mono && bold -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); mono -> Typeface.MONOSPACE; bold -> Typeface.DEFAULT_BOLD; else -> Typeface.DEFAULT }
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
        head.addView(tv(22f, bold = true).apply { text = "Fast charge" })
        root.addView(head)

        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(Pal.surface, 14f, Pal.stroke); setPadding(dp(14), dp(12), dp(14), dp(12)) }
        verdict = tv(17f, bold = true)
        detail = tv(12.5f, Pal.muted).apply { setPadding(0, dp(4), 0, 0); setLineSpacing(0f, 1.15f) }
        live = tv(12.5f, Pal.consoleText, bold = true, mono = true).apply { setPadding(0, dp(8), 0, 0) }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = (FastCharge.RUN_MS / 1000).toInt(); progress = 0
            progressTintList = ColorStateList.valueOf(Pal.accent); progressBackgroundTintList = ColorStateList.valueOf(Pal.surface2)
        }
        card.addView(verdict); card.addView(detail); card.addView(live)
        card.addView(progress, lp(top = 8, hgt = dp(5)))
        root.addView(card, lp(top = 12))

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        action = tv(17f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER; background = rounded(Pal.accent, 14f); isClickable = true
            setOnClickListener { onAction() }
        }
        share = tv(15f, Pal.text, bold = true).apply {
            text = "Share"; gravity = Gravity.CENTER; background = rounded(Pal.surface2, 14f, Pal.stroke); isClickable = true
            setOnClickListener { onShare() }
        }
        row.addView(action, LinearLayout.LayoutParams(0, dp(54), 1f))
        row.addView(share, LinearLayout.LayoutParams(dp(96), dp(54)).apply { leftMargin = dp(8) })
        root.addView(row, lp(top = 12))

        root.addView(tv(11.5f, Pal.muted).apply {
            text = "Use the charger and cable you want to check, battery below 80 %. Tap Start, then plug the charger in " +
                "(or start with it already plugged). Keep this screen open for 60 s. Needs root (grant HW Test in KernelSU / Magisk); " +
                "only reads values, changes nothing. Report: " +
                Report.publicDir().path.replace(Environment.getExternalStorageDirectory().path, "/sdcard") + "/fastcharge-latest.txt"
            setPadding(dp(2), dp(8), dp(2), 0)
        })

        report = tv(10.5f, Pal.consoleText, mono = true).apply { setPadding(dp(10), dp(8), dp(10), dp(8)); setTextIsSelectable(true); setHorizontallyScrolling(true) }
        val hs = HorizontalScrollView(this).apply { addView(report) }
        val sv = ScrollView(this).apply { addView(hs); background = rounded(Pal.console, 12f, Pal.stroke); isFillViewport = true }
        root.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) })
        setContentView(root)
    }

    private fun setRunning(on: Boolean) {
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            action.text = "Stop"; action.background = rounded(Pal.fail, 14f)
            share.alpha = 0.4f
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            action.text = "Start"; action.background = rounded(Pal.accent, 14f)
            share.alpha = if (lastFile != null) 1f else 0.4f
        }
    }

    private fun showIdle() {
        val txt = FastCharge.latestText(this)
        val file = listOf(File(Report.publicDir(), "fastcharge-latest.txt"), File(filesDir, "fastcharge/fastcharge-latest.txt")).firstOrNull { it.canRead() }
        lastFile = file
        lastVerdict = txt?.lines()?.firstOrNull { it.startsWith("VERDICT: ") }?.removePrefix("VERDICT: ").orEmpty()
        verdict.text = if (lastVerdict.isNotEmpty()) "Last: $lastVerdict" else "Ready"
        verdict.setTextColor(Pal.text)
        detail.text = if (txt != null) "Tap Start for a new check, or Share to send the last report." else "Tap Start, then plug the charger in."
        live.text = ""
        progress.progress = 0
        report.text = txt ?: "No fast charge report yet."
        setRunning(false)
    }

    private fun onAction() {
        val r = FastCharge.running
        if (r != null) { r.stopRequested = true; detail.text = "Stopping…"; return }
        sign = 0; plugT = -1
        report.text = ""
        verdict.text = "Starting…"; verdict.setTextColor(Pal.user)
        detail.text = "Checking root access…"
        live.text = ""
        if (FastCharge.start(this, this) == null) return
        setRunning(true)
    }

    private fun onShare() {
        android.util.Log.i("hwtest", "share: file=${lastFile?.name} running=${FastCharge.running != null}")
        val f = lastFile ?: run { Toast.makeText(this, "No report yet", Toast.LENGTH_SHORT).show(); return }
        if (FastCharge.running != null) return
        try {
            val subj = "HW Test fast charge: ${lastVerdict.ifEmpty { "report" }}"
            startActivity(ShareProvider.shareIntent(this, f, subj, "$subj (${Build.MODEL}, ${Build.DISPLAY})"))
        } catch (t: Throwable) {
            android.util.Log.e("hwtest", "share failed", t)
            Toast.makeText(this, "Share failed: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onSample(s: FastCharge.Sample, phase: String) {
        h.post {
            val r = FastCharge.running
            val charging = s.s("battery/status").equals("Charging", true) || s.bmStatus == BatteryManager.BATTERY_STATUS_CHARGING
            val ua = s.batUa
            if (sign == 0 && charging && ua != null && ua != 0L) sign = if (ua < 0) -1 else 1
            if (plugT < 0 && s.isPlugged) plugT = s.t
            verdict.setTextColor(Pal.user)
            when (phase) {
                "waiting for charger" -> {
                    verdict.text = "Plug the charger in"
                    detail.text = "Waiting up to ${FastCharge.WAIT_PLUG_MS / 1000 - s.t / 1000} s · root ${if (r?.root == true) "yes" else "NO (limited)"}"
                }
                "reading logs" -> { verdict.text = "Reading logs…"; detail.text = "services, dumpsys battery, dmesg, avc" }
                else -> {
                    val sec = ((s.t - plugT) / 1000).coerceAtLeast(0)
                    verdict.text = "● Recording ${sec} / ${FastCharge.RUN_MS / 1000} s"
                    verdict.setTextColor(Pal.fail)
                    detail.text = "Keep the charger plugged and this screen open · root ${if (r?.root == true) "yes" else "NO (limited)"}" +
                        (if (sign != 0) " · charging current is ${if (sign < 0) "negative" else "positive"} in bms/current_now" else "")
                    progress.progress = sec.toInt()
                }
            }
            live.text = FastCharge.live(s, if (sign == 0) 1 else sign)
            val samples = r?.samples?.let { synchronized(it) { it.takeLast(12) } }.orEmpty()
            report.text = samples.joinToString("\n") { String.format(java.util.Locale.ROOT, "%5.1fs  %s", it.t / 1000.0, FastCharge.live(it, if (sign == 0) 1 else sign)) }
        }
    }

    override fun onDone(r: FastCharge.Result) {
        h.post {
            lastFile = r.txtFile
            lastVerdict = r.verdict
            verdict.text = r.verdict.ifEmpty { "Done" }
            verdict.setTextColor(when (r.json.optJSONObject("verdict")?.optString("code")) {
                "fast", "pump_unverified" -> Pal.pass; "not_verified", "verified_no_pump" -> Pal.user; else -> Pal.fail
            })
            val why = r.json.optJSONObject("verdict")?.optJSONArray("why")
            detail.text = (if (why != null && why.length() > 0) why.optString(0) + "\n" else "") +
                (r.txtFile?.let { "Saved " + it.path.replace(Environment.getExternalStorageDirectory().path, "/sdcard") + " · tap Share to send it" } ?: "Could not save the report")
            report.text = r.txt
            progress.progress = progress.max
            setRunning(false)
        }
    }
}
