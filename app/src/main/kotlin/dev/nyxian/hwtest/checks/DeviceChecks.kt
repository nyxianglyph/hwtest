package dev.nyxian.hwtest.checks

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.hardware.display.DisplayManager
import android.hardware.fingerprint.FingerprintManager
import android.os.CancellationSignal
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.view.Choreographer
import android.view.Display
import dev.nyxian.hwtest.CheckDef
import dev.nyxian.hwtest.Ctx
import dev.nyxian.hwtest.Mode
import dev.nyxian.hwtest.check
import dev.nyxian.hwtest.round1
import dev.nyxian.hwtest.round2
import dev.nyxian.hwtest.sleepMs
import dev.nyxian.hwtest.waitMs
import java.util.concurrent.CountDownLatch
import kotlin.math.sqrt

object DeviceChecks {

    fun all(): List<CheckDef> = listOf(display(), refreshMeasure(), vibratorInfo(), vibratorEffect(), biometrics(), biometricPrompt())

    private fun display() = check("display", "Display", Mode.PARALLEL, 15_000) { c, s ->
        val dm = c.svc<DisplayManager>()!!
        val d = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: run { s.fail("no default display"); return@check }
        val modes = d.supportedModes
        s.v("displays", dm.displays.size)
        s.v("modes", modes.map { "${it.physicalWidth}x${it.physicalHeight}@${round1(it.refreshRate.toDouble())}" })
        val rates = modes.map { round1(it.refreshRate.toDouble()) }.distinct().sorted()
        s.v("refresh_rates", rates)
        s.v("active_mode", d.mode.let { "${it.physicalWidth}x${it.physicalHeight}@${round1(it.refreshRate.toDouble())}" })
        s.v("refresh_rate_now", round1(d.refreshRate.toDouble()))
        s.v("alternative_rates_active_mode", d.mode.alternativeRefreshRates.map { round1(it.toDouble()) })
        val hdr = d.mode.supportedHdrTypes.map {
            when (it) { 1 -> "dolby_vision"; 2 -> "hdr10"; 3 -> "hlg"; 4 -> "hdr10plus"; else -> "type$it" }
        }
        s.v("hdr_types", hdr)
        s.v("hdr_sdr_ratio_available", d.isHdrSdrRatioAvailable)
        if (d.isHdrSdrRatioAvailable) s.v("hdr_sdr_ratio", round2(d.hdrSdrRatio.toDouble()))
        s.v("wide_color_gamut", d.isWideColorGamut)
        s.v("preferred_wide_gamut", d.preferredWideGamutColorSpace?.name)
        val hc = d.hdrCapabilities
        if (hc != null) s.v("hdr_luminance", mapOf("max" to hc.desiredMaxLuminance, "max_avg" to hc.desiredMaxAverageLuminance, "min" to hc.desiredMinLuminance))
        val dmet = c.app.resources.displayMetrics
        s.v("density_dpi", dmet.densityDpi)
        s.v("cutout", d.cutout?.boundingRects?.size ?: 0)
        s.v("brightness_setting", try { Settings.System.getInt(c.app.contentResolver, Settings.System.SCREEN_BRIGHTNESS) } catch (_: Throwable) { null })
        s.v("brightness_auto", try { Settings.System.getInt(c.app.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE) == 1 } catch (_: Throwable) { null })
        s.v("auto_brightness_feature", c.feature("android.hardware.sensor.light"))
        if (c.priv.any) {
            val ds = c.priv.run("dumpsys display", 10_000).orEmpty()
            val want = listOf("mBrightnessMin", "mBrightnessMax", "brightnessMinimum", "brightnessMaximum", "mBrightnessDefault",
                "highBrightnessMode", "hbmMode", "mScreenBrightnessRangeMinimum", "mScreenBrightnessRangeMaximum", "mBrightnessRampRate")
            s.v("brightness_info", ds.lines().map { it.trim() }.filter { l -> !l.contains("BrightnessEvent") && want.any { l.startsWith(it) || l.contains("$it=") } }.distinct().take(12))
            for (p in listOf("/sys/class/leds/lcd-backlight", "/sys/class/backlight/panel0-backlight", "/sys/class/leds/lcd-backlight1")) {
                val max = c.priv.readFile("$p/max_brightness")?.trim()
                if (!max.isNullOrEmpty() && max.all { it.isDigit() }) {
                    s.v("sysfs_backlight", mapOf("node" to p, "max" to max, "now" to c.priv.readFile("$p/brightness")?.trim()))
                    break
                }
            }
        }
        if (modes.isEmpty()) s.fail("no display modes") else s.pass()
    }

    /** Requests the highest refresh mode for our window and measures vsync with Choreographer. */
    private fun refreshMeasure() = check("display.refresh_measured", "Display refresh rate (measured)", Mode.SEQUENTIAL, 20_000) { c, s ->
        val dm = c.svc<DisplayManager>()!!
        val d = dm.getDisplay(Display.DEFAULT_DISPLAY)!!
        val cur = d.mode
        val sameRes = d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
        val results = LinkedHashMap<String, Any?>()
        var worst = 0.0
        val targets = sameRes.sortedByDescending { it.refreshRate }.distinctBy { Math.round(it.refreshRate) }.take(3)
        for (m in targets) {
            val fps = measureWithMode(c, m.modeId, 1500)
            val want = m.refreshRate.toDouble()
            results["${Math.round(want)}Hz"] = fps?.let { round1(it) }
            if (fps != null) worst = maxOf(worst, kotlin.math.abs(fps - want) / want)
        }
        s.v("requested_vs_measured", results)
        s.v("max_rate", targets.firstOrNull()?.refreshRate?.let { round1(it.toDouble()) })
        if (results.values.all { it == null }) s.fail("no frames measured")
        else if (worst > 0.12) s.fail("measured rate differs >12% from requested mode")
        else s.pass()
    }

    private fun measureWithMode(c: Ctx, modeId: Int, ms: Long): Double? {
        val times = ArrayList<Long>()
        val done = CountDownLatch(1)
        var oldMode = 0
        c.ui.onUi { act ->
            val lp = act.window.attributes
            oldMode = lp.preferredDisplayModeId
            lp.preferredDisplayModeId = modeId
            act.window.attributes = lp
            val ch = Choreographer.getInstance()
            val start = System.nanoTime()
            val warm = 400_000_000L
            val cb = object : Choreographer.FrameCallback {
                override fun doFrame(t: Long) {
                    if (t - start > warm) times += t
                    act.window.decorView.invalidate()
                    if (t - start < warm + ms * 1_000_000L) ch.postFrameCallback(this) else done.countDown()
                }
            }
            ch.postFrameCallback(cb)
        }
        done.waitMs(ms + 3000)
        c.ui.onUi { act ->
            val lp = act.window.attributes
            lp.preferredDisplayModeId = oldMode
            act.window.attributes = lp
        }
        if (times.size < 10) return null
        val iv = times.zipWithNext { a, b -> (b - a).toDouble() }.sorted()
        val median = iv[iv.size / 2]
        return 1e9 / median
    }

    private fun vibratorInfo() = check("vibrator", "Vibrator capabilities", Mode.PARALLEL, 10_000) { c, s ->
        val vm = c.svc<VibratorManager>() ?: run { s.skip("no VibratorManager"); return@check }
        val v = vm.defaultVibrator
        if (!v.hasVibrator()) { s.skip("no vibrator"); return@check }
        s.v("vibrator_ids", vm.vibratorIds.size)
        s.v("amplitude_control", v.hasAmplitudeControl())
        val effects = mapOf("click" to VibrationEffect.EFFECT_CLICK, "tick" to VibrationEffect.EFFECT_TICK,
            "heavy_click" to VibrationEffect.EFFECT_HEAVY_CLICK, "double_click" to VibrationEffect.EFFECT_DOUBLE_CLICK)
        val sup = v.areEffectsSupported(*effects.values.toIntArray())
        s.v("effects", effects.keys.zip(sup.toList()).associate { (k, x) -> k to when (x) { 1 -> "yes"; 2 -> "no"; else -> "unknown" } })
        val prims = mapOf("click" to VibrationEffect.Composition.PRIMITIVE_CLICK, "tick" to VibrationEffect.Composition.PRIMITIVE_TICK,
            "low_tick" to VibrationEffect.Composition.PRIMITIVE_LOW_TICK, "quick_rise" to VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
            "slow_rise" to VibrationEffect.Composition.PRIMITIVE_SLOW_RISE, "quick_fall" to VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
            "thud" to VibrationEffect.Composition.PRIMITIVE_THUD, "spin" to VibrationEffect.Composition.PRIMITIVE_SPIN)
        val ps = v.arePrimitivesSupported(*prims.values.toIntArray())
        s.v("primitives", prims.keys.zip(ps.toList()).filter { it.second }.map { it.first })
        s.v("resonant_frequency_hz", v.resonantFrequency.let { if (it.isNaN()) null else round1(it.toDouble()) })
        s.v("q_factor", v.qFactor.let { if (it.isNaN()) null else round1(it.toDouble()) })
        if (android.os.Build.VERSION.SDK_INT >= 36) {
            try { s.v("envelope_effects", v.areEnvelopeEffectsSupported()) } catch (_: Throwable) {}
        }
        s.pass()
    }

    /** Vibrates 400 ms and checks that the accelerometer sees it. */
    private fun vibratorEffect() = check("vibrator.effect", "Vibrator effect (accelerometer loopback)", Mode.SEQUENTIAL, 15_000) { c, s ->
        val vm = c.svc<VibratorManager>() ?: run { s.skip("no VibratorManager"); return@check }
        val v = vm.defaultVibrator
        if (!v.hasVibrator()) { s.skip("no vibrator"); return@check }
        val sm = c.svc<SensorManager>()!!
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val samples = java.util.Collections.synchronizedList(ArrayList<Pair<Long, Double>>())
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) { samples += e.timestamp to sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble()) }
            override fun onAccuracyChanged(p0: Sensor?, p1: Int) {}
        }
        if (acc != null) sm.registerListener(l, acc, SensorManager.SENSOR_DELAY_FASTEST, c.cb)
        try {
            sleepMs(600)
            val tStart = android.os.SystemClock.elapsedRealtimeNanos()
            val eff = if (v.hasAmplitudeControl()) VibrationEffect.createOneShot(400, 255) else VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE)
            v.vibrate(eff, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
            sleepMs(500)
            val tEnd = android.os.SystemClock.elapsedRealtimeNanos()
            sleepMs(100)
            if (acc == null) { s.user("no accelerometer to verify; check that the phone vibrated"); return@check }
            val list = synchronized(samples) { samples.toList() }
            fun sd(xs: List<Double>): Double { if (xs.size < 5) return 0.0; val m = xs.average(); return sqrt(xs.sumOf { (it - m) * (it - m) } / xs.size) }
            val base = sd(list.filter { it.first < tStart - 50_000_000 }.map { it.second })
            val during = sd(list.filter { it.first in (tStart + 50_000_000)..tEnd }.map { it.second })
            s.v("accel_sd_before", Math.round(base * 10000) / 10000.0)
            s.v("accel_sd_during", Math.round(during * 10000) / 10000.0)
            val ratio = if (base > 0) during / base else if (during > 0) 99.0 else 0.0
            s.v("ratio", round1(ratio))
            if (ratio >= 1.5 && during > 0.01) s.pass() else s.user("vibration not seen by accelerometer (soft surface? haptics off?) - confirm by feel")
        } finally { sm.unregisterListener(l) }
    }

    private fun bmCode(code: Int) = when (code) {
        BiometricManager.BIOMETRIC_SUCCESS -> "ready"
        BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> "no_hardware"
        BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> "hw_unavailable"
        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> "none_enrolled"
        BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> "security_update_required"
        else -> "code$code"
    }

    @Suppress("DEPRECATION")
    private fun biometrics() = check("biometrics", "Biometrics (fingerprint, face)", Mode.PARALLEL, 15_000) { c, s ->
        val bm = c.svc<BiometricManager>()!!
        val strong = bmCode(bm.canAuthenticate(Authenticators.BIOMETRIC_STRONG))
        val weak = bmCode(bm.canAuthenticate(Authenticators.BIOMETRIC_WEAK))
        s.v("strong", strong)
        s.v("weak", weak)
        s.v("device_credential", bmCode(bm.canAuthenticate(Authenticators.DEVICE_CREDENTIAL)))
        val fpFeat = c.feature("android.hardware.fingerprint")
        val faceFeat = c.feature("android.hardware.biometrics.face")
        s.v("feature_fingerprint", fpFeat)
        s.v("feature_face", faceFeat)
        s.v("feature_iris", c.feature("android.hardware.biometrics.iris"))
        val fpm = c.svc<FingerprintManager>()
        if (fpm != null) {
            try { s.v("fp_hardware_detected", fpm.isHardwareDetected); s.v("fp_enrolled", fpm.hasEnrolledFingerprints()) } catch (_: Throwable) {}
        }
        if (c.priv.any) {
            for (svc in listOf("fingerprint", "face")) {
                val out = c.priv.run("dumpsys $svc", 8_000) ?: continue
                val keep = out.lines().map { it.trim() }.filter { l ->
                    listOf("sensorType", "sensorStrength", "\"count\"", "count:", "enrolled", "SensorProps", "halControlsIllumination", "sensorLocation", "supportsFace", "lockout").any { l.contains(it) }
                }.distinct().take(12)
                s.v("dumpsys_$svc", keep)
            }
        }
        val problems = ArrayList<String>()
        if (fpFeat && fpm != null && !fpm.isHardwareDetected) problems += "fingerprint declared but HAL not detected"
        if (strong == "hw_unavailable" || weak == "hw_unavailable") problems += "biometric HAL unavailable"
        when {
            problems.isNotEmpty() -> s.fail(problems.joinToString("; "))
            !fpFeat && !faceFeat -> s.skip("no biometric hardware declared")
            strong == "none_enrolled" && weak == "none_enrolled" -> s.pass("hardware ready, nothing enrolled")
            else -> s.pass()
        }
    }

    private fun biometricPrompt() = check("biometrics.prompt", "Biometric authenticate prompt", Mode.INTERACTIVE, 60_000) { c, s ->
        if (!c.opts.interactive || !c.opts.biometricPrompt) { s.skip("not opted in (biometric option)"); return@check }
        val bm = c.svc<BiometricManager>()!!
        if (bm.canAuthenticate(Authenticators.BIOMETRIC_WEAK) != BiometricManager.BIOMETRIC_SUCCESS) { s.skip("no enrolled biometric"); return@check }
        val done = CountDownLatch(1)
        val cancel = CancellationSignal()
        var outcome = ""
        var type = -1
        c.ui.onUi { act ->
            val p = BiometricPrompt.Builder(act)
                .setTitle("HW Test")
                .setSubtitle("Authenticate with fingerprint or face")
                .setAllowedAuthenticators(Authenticators.BIOMETRIC_WEAK)
                .setNegativeButton("Skip", act.mainExecutor) { _, _ -> outcome = "skipped"; done.countDown() }
                .build()
            p.authenticate(cancel, act.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) { outcome = "ok"; type = r.authenticationType; done.countDown() }
                override fun onAuthenticationError(code: Int, msg: CharSequence) { outcome = "error $code"; done.countDown() }
            })
        }
        if (!done.waitMs(c.opts.userTimeoutMs + 10_000)) { cancel.cancel(); s.user("no authentication within timeout"); return@check }
        s.v("outcome", outcome)
        s.v("type", when (type) { 1 -> "credential"; 2 -> "biometric"; else -> "$type" })
        when {
            outcome == "ok" -> s.pass()
            outcome == "skipped" -> s.skip("skipped by user")
            else -> s.user("prompt ended: $outcome")
        }
    }
}
