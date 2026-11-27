package dev.nyxian.hwtest

import android.os.SystemClock
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Runs every check. Order:
 *  1. BACKGROUND checks start first and run for the whole session (GNSS fix).
 *  2. PARALLEL checks (passive, read-only) on a small pool.
 *  3. SEQUENTIAL checks one by one (camera, audio, radios: things that compete for hardware).
 *  4. DISRUPTIVE checks (radio on/off cycles), restored right after.
 *  5. INTERACTIVE checks together, sharing one on-screen prompt window.
 *  6. Wait for BACKGROUND, run restore actions.
 * A check never stops the run: exceptions become FAIL, timeouts become FAIL "timeout".
 */
class Runner(private val ctx: Ctx, private val listener: (List<Result>) -> Unit) {
    private val exec = Executors.newCachedThreadPool { r -> Thread(r, "hwtest-check").apply { isDaemon = true } }
    val all = java.util.Collections.synchronizedList(ArrayList<Result>())
    var restoreLog: List<String> = emptyList()

    fun run(checks: List<CheckDef>): List<Result> {
        val selected = checks.filter { c ->
            val o = ctx.opts
            (o.only.isEmpty() || o.only.any { c.id == it || c.id.startsWith("$it.") || c.id.startsWith(it) }) &&
                o.skip.none { c.id == it || c.id.startsWith("$it.") }
        }
        val byMode = selected.groupBy { it.mode }

        val bg = byMode[Mode.BACKGROUND].orEmpty().map { def -> def to exec.submit<List<Result>> { runOne(def) } }

        // Parallel, read-only checks: 4 at a time.
        val pool = Executors.newFixedThreadPool(4) { r -> Thread(r, "hwtest-par").apply { isDaemon = true } }
        val par = byMode[Mode.PARALLEL].orEmpty().map { def -> pool.submit<List<Result>> { runOne(def) } }
        par.forEach { it.getQuiet() }
        pool.shutdown()

        for (def in byMode[Mode.SEQUENTIAL].orEmpty()) runOne(def)
        for (def in byMode[Mode.DISRUPTIVE].orEmpty()) runOne(def)

        val inter = byMode[Mode.INTERACTIVE].orEmpty().map { def -> exec.submit<List<Result>> { runOne(def) } }
        inter.forEach { it.getQuiet() }

        for ((def, f) in bg) {
            ctx.ui.progress("Waiting for ${def.title}…")
            f.getQuiet()
        }
        restoreLog = ctx.runRestores()
        exec.shutdown()
        return all.toList()
    }

    private fun <T> Future<T>.getQuiet(): T? = try { get() } catch (_: Throwable) { null }

    fun runOne(def: CheckDef): List<Result> {
        ctx.ui.progress("Running ${def.title}…")
        val sink = Sink(def)
        val t0 = SystemClock.elapsedRealtime()
        val f = exec.submit { def.body(ctx, sink) }
        var timedOut = false
        try {
            f.get(def.timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            timedOut = true
            f.cancel(true)
        } catch (e: ExecutionException) {
            val c = e.cause ?: e
            if (c is SkipException) sink.main.skip(Redact.text(c.message))
            else sink.main.fail(Redact.text("${c.javaClass.simpleName}: ${c.message}"))
        } catch (e: Throwable) {
            sink.main.fail(Redact.text("${e.javaClass.simpleName}: ${e.message}"))
        }
        val dt = SystemClock.elapsedRealtime() - t0
        val res = synchronized(sink.results) { sink.results.toList() }
        for (r in res) {
            if (r.status == null) {
                if (timedOut) r.fail("timeout after ${def.timeoutMs / 1000}s") else r.pass()
            }
            if (r === sink.main) r.durationMs = dt
        }
        // A main result with no verdict of its own but subs: summarize.
        all += res
        listener(res)
        return res
    }
}
