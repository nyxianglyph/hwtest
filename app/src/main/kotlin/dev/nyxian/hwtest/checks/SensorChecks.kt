package dev.nyxian.hwtest.checks

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import dev.nyxian.hwtest.CheckDef
import dev.nyxian.hwtest.Ctx
import dev.nyxian.hwtest.Mode
import dev.nyxian.hwtest.check
import dev.nyxian.hwtest.round1
import dev.nyxian.hwtest.round2
import dev.nyxian.hwtest.sleepMs
import dev.nyxian.hwtest.waitUntil
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

object SensorChecks {

    private const val READ_MS = 3_000L

    fun all(): List<CheckDef> = listOf(sensors(), proximityUser(), lightUser())

    private fun slug(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(40)

    private fun typeShort(s: Sensor): String = s.stringType.substringAfterLast('.').let { if (it.isEmpty()) "type${s.type}" else slug(it) }

    private fun mode(s: Sensor) = when (s.reportingMode) {
        Sensor.REPORTING_MODE_CONTINUOUS -> "continuous"; Sensor.REPORTING_MODE_ON_CHANGE -> "on_change"
        Sensor.REPORTING_MODE_ONE_SHOT -> "one_shot"; Sensor.REPORTING_MODE_SPECIAL_TRIGGER -> "special"; else -> "?"
    }

    private fun sensors() = check("sensors", "Sensors (list + read)", Mode.SEQUENTIAL, 30_000) { c, s ->
        val sm = c.svc<SensorManager>()!!
        val list = sm.getSensorList(Sensor.TYPE_ALL)
        s.v("count", list.size)
        s.v("wakeup_count", list.count { it.isWakeUpSensor })
        s.v("dynamic_sensor_discovery", sm.isDynamicSensorDiscoverySupported)
        val standard = mapOf(Sensor.TYPE_ACCELEROMETER to "accelerometer", Sensor.TYPE_GYROSCOPE to "gyroscope", Sensor.TYPE_MAGNETIC_FIELD to "magnetometer",
            Sensor.TYPE_LIGHT to "light", Sensor.TYPE_PROXIMITY to "proximity", Sensor.TYPE_PRESSURE to "barometer", Sensor.TYPE_STEP_COUNTER to "step_counter",
            Sensor.TYPE_GAME_ROTATION_VECTOR to "game_rotation_vector", Sensor.TYPE_ROTATION_VECTOR to "rotation_vector", Sensor.TYPE_HINGE_ANGLE to "hinge")
        s.v("standard_present", standard.filterKeys { sm.getDefaultSensor(it) != null }.values.toList())
        s.v("standard_missing", standard.filterKeys { sm.getDefaultSensor(it) == null }.values.toList())

        val counts = ConcurrentHashMap<Int, AtomicInteger>()
        val firstT = ConcurrentHashMap<Int, Long>()
        val lastT = ConcurrentHashMap<Int, Long>()
        val firstV = ConcurrentHashMap<Int, List<Double>>()
        val lastV = ConcurrentHashMap<Int, List<Double>>()
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val h = System.identityHashCode(e.sensor)
                counts.getOrPut(h) { AtomicInteger() }.incrementAndGet()
                firstT.putIfAbsent(h, e.timestamp); lastT[h] = e.timestamp
                val v = e.values.take(3).map { round2(it.toDouble()) }
                firstV.putIfAbsent(h, v); lastV[h] = v
            }
            override fun onAccuracyChanged(p0: Sensor?, p1: Int) {}
        }
        val tested = list.filter { it.reportingMode == Sensor.REPORTING_MODE_CONTINUOUS || it.reportingMode == Sensor.REPORTING_MODE_ON_CHANGE }
        val registered = HashMap<Int, Boolean>()
        for (sn in tested) registered[System.identityHashCode(sn)] = try { sm.registerListener(l, sn, SensorManager.SENSOR_DELAY_GAME, c.cb) } catch (_: Throwable) { false }
        sleepMs(READ_MS)
        sm.unregisterListener(l)
        sleepMs(100)

        val used = HashMap<String, Int>()
        val fails = ArrayList<String>()
        for (sn in list) {
            var id = "sensor.${typeShort(sn)}.${slug(sn.name)}" + if (sn.isWakeUpSensor && !sn.name.contains("wake", true)) ".wakeup" else ""
            val dup = used.merge(id, 1, Int::plus)!!
            if (dup > 1) id += ".$dup"
            val r = s.sub(id, "${sn.name} (${sn.stringType.substringAfterLast('.')})")
            val h = System.identityHashCode(sn)
            r.v("vendor", sn.vendor)
            r.v("version", sn.version)
            r.v("mode", mode(sn))
            r.v("max_range", round2(sn.maximumRange.toDouble()))
            r.v("power_ma", round2(sn.power.toDouble()))
            r.v("min_delay_us", sn.minDelay)
            r.v("wakeup", sn.isWakeUpSensor)
            val n = counts[h]?.get() ?: 0
            if (sn !in tested) { r.skip("${mode(sn)} sensor, not exercised"); continue }
            r.v("events", n)
            if (n >= 2) {
                val dt = ((lastT[h] ?: 0L) - (firstT[h] ?: 0L)) / 1e9
                if (dt > 0) r.v("rate_hz", round1((n - 1) / dt))
            }
            r.v("first", firstV[h]); r.v("last", lastV[h])
            when {
                registered[h] != true -> { r.fail("registerListener failed"); fails += sn.name }
                sn.reportingMode == Sensor.REPORTING_MODE_CONTINUOUS && n == 0 -> { r.fail("no events in ${READ_MS / 1000}s"); fails += sn.name }
                sn.reportingMode == Sensor.REPORTING_MODE_ON_CHANGE && n == 0 -> r.skip("on-change sensor reported nothing (needs a change)")
                else -> r.pass()
            }
        }
        s.v("silent_sensors", fails)
        if (list.isEmpty()) s.fail("no sensors") else if (fails.isEmpty()) s.pass() else s.fail("${fails.size} sensor(s) silent: ${fails.take(5).joinToString()}")
    }

    /** Waits for a user-provoked change on a sensor. */
    private fun watch(c: Ctx, type: Int, key: String, prompt: String, changed: (first: Float, now: Float, max: Float) -> Boolean, s: dev.nyxian.hwtest.Sink) {
        val sm = c.svc<SensorManager>()!!
        val sn = sm.getDefaultSensor(type) ?: run { s.skip("no sensor"); return }
        if (!c.opts.interactive) { s.user("non-interactive run; needs a hand over the sensor"); return }
        val first = AtomicReference<Float?>(null)
        val now = AtomicReference<Float?>(null)
        val seen = java.util.Collections.synchronizedSet(LinkedHashSet<Float>())
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) { first.compareAndSet(null, e.values[0]); now.set(e.values[0]); if (seen.size < 50) seen += e.values[0] }
            override fun onAccuracyChanged(p0: Sensor?, p1: Int) {}
        }
        sm.registerListener(l, sn, SensorManager.SENSOR_DELAY_GAME, c.cb)
        c.ui.prompt(key, prompt)
        val t0 = SystemClock.elapsedRealtime()
        try {
            val ok = waitUntil(c.opts.userTimeoutMs, 50) {
                val f = first.get(); val x = now.get()
                f != null && x != null && changed(f, x, sn.maximumRange)
            }
            s.v("first", first.get()?.let { round1(it.toDouble()) })
            s.v("values_seen", synchronized(seen) { seen.take(10).map { round1(it.toDouble()) } })
            if (ok) { s.v("reaction_ms", SystemClock.elapsedRealtime() - t0); s.pass() }
            else if (first.get() == null) s.fail("sensor sent no events")
            else s.user("no change seen within ${c.opts.userTimeoutMs / 1000}s")
        } finally {
            sm.unregisterListener(l)
            c.ui.prompt(key, null)
        }
    }

    private fun proximityUser() = check("sensor.proximity_user", "Proximity reacts to hand", Mode.INTERACTIVE, 60_000) { c, s ->
        watch(c, Sensor.TYPE_PROXIMITY, "prox", "Cover the top of the screen (earpiece area) with your hand", { f, x, _ -> x != f }, s)
    }

    private fun lightUser() = check("sensor.light_user", "Light sensor reacts", Mode.INTERACTIVE, 60_000) { c, s ->
        watch(c, Sensor.TYPE_LIGHT, "light", "…then uncover it / move it toward a light (light sensor)", { f, x, _ ->
            if (f < 5f) x > f + 20f else (x < f * 0.4f || x > f * 2.5f)
        }, s)
    }
}
