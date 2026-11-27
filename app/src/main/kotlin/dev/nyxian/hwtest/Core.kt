package dev.nyxian.hwtest

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class Status(val label: String) {
    PASS("PASS"), FAIL("FAIL"), SKIP("SKIP"), NEEDS_USER("NEEDS-USER");
}

/** One reported line: a check (or a sub-check such as one camera) with its verdict and values. */
class Result(val id: String, val title: String) {
    @Volatile var status: Status? = null
    @Volatile var reason: String = ""
    val values: MutableMap<String, Any?> = Collections.synchronizedMap(LinkedHashMap())
    var durationMs: Long = 0

    fun pass(why: String = "") = set(Status.PASS, why)
    fun fail(why: String) = set(Status.FAIL, why)
    fun skip(why: String) = set(Status.SKIP, why)
    fun user(why: String) = set(Status.NEEDS_USER, why)
    fun v(key: String, value: Any?): Result { values[key] = value; return this }

    private fun set(s: Status, why: String): Result { status = s; reason = why; return this }

    /** PASS if [ok], otherwise FAIL with [why]. */
    fun expect(ok: Boolean, why: String, okWhy: String = ""): Result = if (ok) pass(okWhy) else fail(why)
}

/** Thrown inside a check to end it with SKIP. */
class SkipException(msg: String) : Exception(msg)

enum class Mode { BACKGROUND, PARALLEL, SEQUENTIAL, DISRUPTIVE, INTERACTIVE }

class CheckDef(
    val id: String,
    val title: String,
    val mode: Mode,
    val timeoutMs: Long,
    val body: (Ctx, Sink) -> Unit,
)

fun check(id: String, title: String, mode: Mode, timeoutMs: Long, body: (Ctx, Sink) -> Unit) =
    CheckDef(id, title, mode, timeoutMs, body)

/** Collects the results of one check; [main] has the check's own id. */
class Sink(val def: CheckDef) {
    val results: MutableList<Result> = Collections.synchronizedList(ArrayList())
    val main: Result = Result(def.id, def.title).also { results += it }

    fun sub(id: String, title: String): Result = Result(id, title).also { results += it }

    // Shortcuts on main.
    fun pass(why: String = "") = main.pass(why)
    fun fail(why: String) = main.fail(why)
    fun skip(why: String) = main.skip(why)
    fun user(why: String) = main.user(why)
    fun v(key: String, value: Any?) = main.v(key, value)
    fun expect(ok: Boolean, why: String, okWhy: String = "") = main.expect(ok, why, okWhy)
}

data class Options(
    val interactive: Boolean = true,
    val biometricPrompt: Boolean = false,
    val disruptive: Boolean = true,
    val mobileData: Boolean = true,
    val userTimeoutMs: Long = 25_000,
    val only: Set<String> = emptySet(),
    val skip: Set<String> = emptySet(),
)

interface UiHooks {
    /** Shows or updates a user prompt (key identifies the prompt); null text removes it. */
    fun prompt(key: String, text: String?)
    fun progress(text: String)
    /** Appends a line to the console (already redacted by the caller or not, it is redacted here). */
    fun log(line: String)
    /** Runs [block] on the UI thread with the activity and waits for it. */
    fun <T> onUi(block: (Activity) -> T): T
}

class Ctx(
    val app: Context,
    val ui: UiHooks,
    val opts: Options,
    val priv: Priv,
) {
    val cbThread = HandlerThread("hwtest-cb").apply { start() }
    val cb: Handler = Handler(cbThread.looper)
    val main: Handler = Handler(Looper.getMainLooper())
    private val restores = Collections.synchronizedList(ArrayList<Pair<String, () -> Unit>>())
    val shared: MutableMap<String, Any?> = Collections.synchronizedMap(HashMap())

    /** Registers an action that must run at the end of the run (restore state). */
    fun onRestore(name: String, action: () -> Unit) { restores += name to action }

    fun runRestores(): List<String> {
        val out = ArrayList<String>()
        val list = synchronized(restores) { restores.toList().reversed() }
        for ((name, a) in list) {
            try { a(); out += "$name: ok" } catch (t: Throwable) { out += "$name: ${t.javaClass.simpleName} ${t.message}" }
        }
        restores.clear()
        return out
    }

    fun has(perm: String) = app.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    fun needPerm(vararg perms: String) {
        val missing = perms.filter { !has(it) }
        if (missing.isNotEmpty()) throw SkipException("permission not granted: " + missing.joinToString { it.substringAfterLast('.') })
    }

    fun log(line: String) = ui.log(Redact.text(line))

    fun feature(name: String) = app.packageManager.hasSystemFeature(name)

    inline fun <reified T> svc(): T? = app.getSystemService(T::class.java)
}

// ---------- small concurrency helpers ----------

fun sleepMs(ms: Long) = Thread.sleep(ms)

fun CountDownLatch.waitMs(ms: Long): Boolean = await(ms, TimeUnit.MILLISECONDS)

/** Polls [cond] every [stepMs] until true or [timeoutMs] passed. */
fun waitUntil(timeoutMs: Long, stepMs: Long = 100, cond: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        if (cond()) return true
        Thread.sleep(stepMs)
    }
    return cond()
}

/** Registers a receiver on the callback thread for the duration of [block]. */
fun <T> Ctx.withReceiver(filter: IntentFilter, onReceive: (Intent) -> Unit, block: () -> T): T {
    val r = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onReceive(intent)
    }
    app.registerReceiver(r, filter, null, cb, Context.RECEIVER_EXPORTED)
    try { return block() } finally { try { app.unregisterReceiver(r) } catch (_: Throwable) {} }
}

fun stickyIntent(c: Context, action: String): Intent? =
    c.registerReceiver(null, IntentFilter(action), Context.RECEIVER_EXPORTED)

fun round1(d: Double) = Math.round(d * 10.0) / 10.0
fun round2(d: Double) = Math.round(d * 100.0) / 100.0
