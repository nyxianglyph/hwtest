package dev.nyxian.hwtest

import android.app.Activity
import android.app.UiAutomation
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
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

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var promptView: TextView
    private lateinit var summaryView: TextView
    private lateinit var list: LinearLayout
    private lateinit var runBtn: Button
    private lateinit var cbInteractive: CheckBox
    private lateinit var cbDisruptive: CheckBox
    private lateinit var cbMobile: CheckBox
    private lateinit var cbBio: CheckBox
    private val prompts = LinkedHashMap<String, String>()
    private var pendingOpts: Options? = null

    private val colors = mapOf(Status.PASS to 0xFF2E7D32.toInt(), Status.FAIL to 0xFFC62828.toInt(), Status.SKIP to 0xFF757575.toInt(), Status.NEEDS_USER to 0xFFEF6C00.toInt())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(12)) }
        val scroll = ScrollView(this).apply { addView(root); setBackgroundColor(0xFF101214.toInt()) }
        scroll.setOnApplyWindowInsetsListener { v, ins ->
            val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom); ins
        }
        fun tv(size: Float, bold: Boolean = false, color: Int = Color.WHITE) = TextView(this).apply {
            textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(tv(22f, true).apply { text = "HW Test" })
        root.addView(tv(12f, color = 0xFFB0B0B0.toInt()).apply {
            text = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (${android.os.Build.DEVICE}) · Android ${android.os.Build.VERSION.RELEASE} · ${android.os.Build.DISPLAY}"
        })
        cbInteractive = CheckBox(this).apply { text = "Interactive steps (NFC tag, cover sensors)"; isChecked = true; setTextColor(Color.WHITE) }
        cbDisruptive = CheckBox(this).apply { text = "Bluetooth / Wi-Fi off-on cycle (needs root or adb)"; isChecked = true; setTextColor(Color.WHITE) }
        cbMobile = CheckBox(this).apply { text = "Mobile data test (~1 MB)"; isChecked = true; setTextColor(Color.WHITE) }
        cbBio = CheckBox(this).apply { text = "Biometric authenticate prompt"; isChecked = false; setTextColor(Color.WHITE) }
        listOf(cbInteractive, cbDisruptive, cbMobile, cbBio).forEach { root.addView(it) }
        runBtn = Button(this).apply { text = "Run all"; textSize = 18f; setOnClickListener { startRun(optsFromUi()) } }
        root.addView(runBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)))
        status = tv(13f, color = 0xFFB0B0B0.toInt()).apply { text = "Ready." }
        root.addView(status)
        promptView = tv(18f, true, Color.BLACK).apply {
            setBackgroundColor(0xFFFFD54F.toInt()); setPadding(dp(12), dp(12), dp(12), dp(12)); visibility = View.GONE; gravity = Gravity.CENTER
        }
        root.addView(promptView)
        summaryView = tv(15f, true)
        root.addView(summaryView)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)
        setContentView(scroll)
    }

    private fun optsFromUi() = Options(
        interactive = cbInteractive.isChecked, disruptive = cbDisruptive.isChecked,
        mobileData = cbMobile.isChecked, biometricPrompt = cbBio.isChecked,
    )

    private fun handleIntent(i: Intent?) {
        if (i?.getBooleanExtra("autorun", false) != true) return
        fun b(k: String, d: Boolean): Boolean = i.extras?.get(k)?.toString()?.toBooleanStrictOrNull() ?: d
        fun set(k: String) = i.getStringExtra(k)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        val o = Options(
            interactive = b("interactive", true), disruptive = b("disruptive", true), mobileData = b("mobile_data", true),
            biometricPrompt = b("biometric", false), only = set("only"), skip = set("skip"),
            userTimeoutMs = (i.extras?.get("user_timeout")?.toString()?.toLongOrNull() ?: 25L) * 1000,
        )
        cbInteractive.isChecked = o.interactive; cbDisruptive.isChecked = o.disruptive; cbMobile.isChecked = o.mobileData; cbBio.isChecked = o.biometricPrompt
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
        Global.running = true
        runBtn.isEnabled = false
        list.removeAllViews()
        summaryView.text = ""
        val t = Thread({ runAll(o) }, "hwtest-runner")
        t.start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        val o = pendingOpts ?: return
        pendingOpts = null
        // Run regardless; checks whose permission was denied report SKIP.
        Global.running = true
        runBtn.isEnabled = false
        list.removeAllViews()
        Thread({ runAll(o) }, "hwtest-runner").start()
    }

    private val hooks = object : UiHooks {
        override fun prompt(key: String, text: String?) {
            runOnUiThread {
                if (text == null) prompts.remove(key) else prompts[key] = text
                promptView.text = prompts.values.joinToString("\n")
                promptView.visibility = if (prompts.isEmpty()) View.GONE else View.VISIBLE
            }
        }
        override fun progress(text: String) { runOnUiThread { status.text = text } }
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

    private fun runAll(o: Options) {
        try { runAllInner(o) } catch (t: Throwable) {
            android.util.Log.e("hwtest", "run failed", t)
            Global.summary = "ERROR ${t.javaClass.simpleName}: ${t.message}"
            runOnUiThread { status.text = Global.summary; runBtn.isEnabled = true }
            Global.running = false
            Global.done?.countDown()
        }
    }

    private fun runAllInner(o: Options) {
        val started = System.currentTimeMillis()
        val t0 = SystemClock.elapsedRealtime()
        val priv = Priv(Global.ui)
        hooks.progress("Checking root (grant su to HW Test in KernelSU/Magisk to enable root checks)…")
        priv.probeRoot()
        if (priv.any) {
            for (p in listOf("ro.serialno", "ro.boot.serialno")) Redact.addSecret(priv.run("getprop $p", 5_000))
        }
        val ctx = Ctx(applicationContext, hooks, o, priv)
        val runner = Runner(ctx) { rs -> runOnUiThread { rs.forEach { addRow(it) } } }
        val results = try { runner.run(Global.allChecks()) } catch (t: Throwable) {
            runner.all.toList() + Result("runner", "Runner").also { it.fail("${t.javaClass.simpleName}: ${t.message}") }
        }
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (_: Throwable) { "?" }
        val json = Report.toJson(ctx, results, started, SystemClock.elapsedRealtime() - t0, runner.restoreLog, ver)
        val files = try { Report.write(applicationContext, json) } catch (t: Throwable) { emptyList() }
        ctx.cbThread.quitSafely()
        val sum = json.getJSONObject("summary")
        val sumText = Status.entries.joinToString("  ") { "${it.label} ${sum.optInt(it.label)}" }
        val fails = results.filter { it.status == Status.FAIL }.map { it.id }
        Global.summary = sumText
        Global.fails = fails.joinToString(",")
        Global.reportPath = files.firstOrNull()?.path ?: ""
        runOnUiThread {
            summaryView.text = "Done in ${json.get("duration_s")} s — $sumText\nPrivilege: ${priv.tier}\nReport: ${Global.reportPath}"
            status.text = if (fails.isEmpty()) "No failures." else "FAIL: ${fails.joinToString()}"
            runBtn.isEnabled = true
            prompts.clear(); promptView.visibility = View.GONE
        }
        Global.running = false
        Global.done?.countDown()
    }

    private fun addRow(r: Result) {
        val st = r.status ?: Status.FAIL
        val row = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, dp(6), 0, dp(6))
            val vals = synchronized(r.values) { r.values.entries.take(8).joinToString("  ") { "${it.key}=${Report.valueText(it.value).take(80)}" } }
            text = "${st.label}  ${r.id}" + (if (r.reason.isNotEmpty()) "\n${Redact.text(r.reason)}" else "") + (if (vals.isNotEmpty()) "\n${Redact.text(vals)}" else "")
        }
        val badge = View(this).apply { setBackgroundColor(colors[st] ?: Color.GRAY) }
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(badge, LinearLayout.LayoutParams(dp(6), LinearLayout.LayoutParams.MATCH_PARENT).apply { rightMargin = dp(10) })
            addView(row, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        list.addView(line)
    }
}
