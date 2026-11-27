package dev.nyxian.hwtest.checks

import android.Manifest
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.media.audiofx.AudioEffect
import dev.nyxian.hwtest.CheckDef
import dev.nyxian.hwtest.Ctx
import dev.nyxian.hwtest.Mode
import dev.nyxian.hwtest.Result
import dev.nyxian.hwtest.SkipException
import dev.nyxian.hwtest.check
import dev.nyxian.hwtest.round1
import dev.nyxian.hwtest.sleepMs
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

object AudioChecks {

    private const val SR = 48_000

    fun all(): List<CheckDef> = listOf(devices(), effects(), headset(), codecs(), loopback(), earpiece())

    private fun devType(t: Int) = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"; AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "speaker_safe"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"; AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin_mic"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset"; AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired_headphones"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_headset"; AudioDeviceInfo.TYPE_USB_DEVICE -> "usb_device"; AudioDeviceInfo.TYPE_USB_ACCESSORY -> "usb_accessory"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bt_a2dp"; AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt_sco"; AudioDeviceInfo.TYPE_BLE_HEADSET -> "ble_headset"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "ble_speaker"; AudioDeviceInfo.TYPE_BLE_BROADCAST -> "ble_broadcast"; AudioDeviceInfo.TYPE_HEARING_AID -> "hearing_aid"
        AudioDeviceInfo.TYPE_TELEPHONY -> "telephony"; AudioDeviceInfo.TYPE_FM_TUNER -> "fm_tuner"; AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "remote_submix"
        AudioDeviceInfo.TYPE_HDMI -> "hdmi";
        else -> "type$t"
    }

    private fun devices() = check("audio", "Audio devices", Mode.PARALLEL, 10_000) { c, s ->
        val am = c.svc<AudioManager>()!!
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val ins = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        s.v("outputs", outs.map { devType(it.type) }.sorted())
        s.v("inputs", ins.map { devType(it.type) }.sorted())
        s.v("microphones", try { am.microphones.map { mapOf("type" to devType(it.type), "location" to listOf("unknown", "mainbody", "mainbody_movable", "peripheral").getOrNull(it.location), "directionality" to it.directionality) } } catch (_: Throwable) { null })
        s.v("output_sample_rate", am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE))
        s.v("frames_per_buffer", am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER))
        s.v("unprocessed_source", am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED))
        s.v("low_latency", c.feature("android.hardware.audio.low_latency"))
        s.v("pro_audio", c.feature("android.hardware.audio.pro"))
        s.v("mode", am.mode)
        s.v("ringer_mode", listOf("silent", "vibrate", "normal").getOrNull(am.ringerMode))
        s.v("music_volume", "${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}")
        s.v("call_volume", "${am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}/${am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)}")
        val sp = am.spatializer
        s.v("spatializer", mapOf("level" to sp.immersiveAudioLevel, "available" to sp.isAvailable, "enabled" to sp.isEnabled, "head_tracker" to sp.isHeadTrackerAvailable))
        s.v("ultrasound_out", am.getProperty(AudioManager.PROPERTY_SUPPORT_SPEAKER_NEAR_ULTRASOUND))
        val problems = ArrayList<String>()
        if (outs.none { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }) problems += "no builtin speaker"
        if (c.feature("android.hardware.microphone") && ins.none { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }) problems += "no builtin mic"
        if (problems.isEmpty()) s.pass() else s.fail(problems.joinToString())
    }

    private fun effects() = check("audio.effects", "Audio effects", Mode.PARALLEL, 10_000) { c, s ->
        val list = AudioEffect.queryEffects().orEmpty()
        s.v("count", list.size)
        s.v("effects", list.map { "${it.name} [${it.implementor}]" }.sorted())
        val dolby = list.filter { (it.name + it.implementor).contains("dolby", true) || it.name.contains("DAX", false) }
        s.v("dolby", dolby.map { it.name })
        val types = mapOf(AudioEffect.EFFECT_TYPE_EQUALIZER to "equalizer", AudioEffect.EFFECT_TYPE_BASS_BOOST to "bass_boost",
            AudioEffect.EFFECT_TYPE_VIRTUALIZER to "virtualizer", AudioEffect.EFFECT_TYPE_LOUDNESS_ENHANCER to "loudness",
            AudioEffect.EFFECT_TYPE_AEC to "aec", AudioEffect.EFFECT_TYPE_NS to "ns", AudioEffect.EFFECT_TYPE_AGC to "agc",
            AudioEffect.EFFECT_TYPE_DYNAMICS_PROCESSING to "dynamics")
        s.v("standard_types", types.filterKeys { t -> list.any { it.type == t } }.values.sorted())
        if (list.isEmpty()) s.fail("no audio effects reported") else s.pass(if (dolby.isNotEmpty()) "Dolby effect present" else "")
    }

    private fun headset() = check("audio.headset", "Headset detection", Mode.PARALLEL, 10_000) { c, s ->
        val am = c.svc<AudioManager>()!!
        val heads = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_HEARING_AID)
        val found = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in heads }
        s.v("connected", found.map { devType(it.type) }.distinct())
        if (found.isEmpty()) s.skip("no headset connected") else s.pass()
    }

    private fun codecs() = check("media.codecs", "Media codecs", Mode.PARALLEL, 15_000) { c, s ->
        val list = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        val hw = list.filter { it.isHardwareAccelerated && !it.isAlias }
        s.v("total", list.size)
        s.v("hw_decoders", hw.filter { !it.isEncoder }.map { it.name }.sorted())
        s.v("hw_encoders", hw.filter { it.isEncoder }.map { it.name }.sorted())
        fun sup(mime: String, enc: Boolean, w: Int, h: Int, fps: Double) = list.any { ci ->
            ci.isEncoder == enc && ci.isHardwareAccelerated && ci.supportedTypes.contains(mime) &&
                try { ci.getCapabilitiesForType(mime).videoCapabilities?.areSizeAndRateSupported(w, h, fps) == true } catch (_: Throwable) { false }
        }
        s.v("hw_decode", mapOf(
            "avc_1080p60" to sup("video/avc", false, 1920, 1080, 60.0), "hevc_2160p60" to sup("video/hevc", false, 3840, 2160, 60.0),
            "vp9_2160p60" to sup("video/x-vnd.on2.vp9", false, 3840, 2160, 60.0), "av1_2160p60" to sup("video/av01", false, 3840, 2160, 60.0),
            "dolby_vision" to list.any { !it.isEncoder && it.supportedTypes.any { t -> t.contains("dolby-vision") } }))
        s.v("hw_encode", mapOf("avc_1080p60" to sup("video/avc", true, 1920, 1080, 60.0), "hevc_2160p30" to sup("video/hevc", true, 3840, 2160, 30.0)))
        if (hw.none { it.supportedTypes.any { t -> t.startsWith("video/") } }) s.fail("no hardware video codec (Codec2 HAL missing?)") else s.pass()
    }

    // ---------- tone loopback ----------

    private fun tone(freq: Double, ms: Int, amp: Double): ShortArray {
        val n = SR * ms / 1000
        val fade = SR / 100
        return ShortArray(n) { i ->
            val env = minOf(1.0, i / fade.toDouble(), (n - i) / fade.toDouble())
            (sin(2 * PI * freq * i / SR) * amp * env * Short.MAX_VALUE).toInt().toShort()
        }
    }

    /** Goertzel power at [freq] over a window. */
    private fun power(x: ShortArray, from: Int, to: Int, freq: Double): Double {
        if (to <= from) return 0.0
        val k = 2 * cos(2 * PI * freq / SR)
        var s1 = 0.0; var s2 = 0.0
        for (i in from until to) { val s0 = x[i] / 32768.0 + k * s1 - s2; s2 = s1; s1 = s0 }
        val p = s1 * s1 + s2 * s2 - k * s1 * s2
        return p / (to - from).toDouble()
    }

    private fun rmsDb(x: ShortArray, from: Int, to: Int): Double {
        if (to <= from) return -120.0
        var acc = 0.0
        for (i in from until to) { val v = x[i] / 32768.0; acc += v * v }
        return 20 * log10(sqrt(acc / (to - from)) + 1e-9)
    }

    /**
     * Plays a tone on [out] (with [usage]) while recording from [mic]; returns SNR in dB of the tone
     * bin during playback versus silence before it, plus levels.
     */
    private fun loop(c: Ctx, out: AudioDeviceInfo?, mic: AudioDeviceInfo?, usage: Int, freq: Double, r: Result, prefix: String = ""): Double {
        val recBuf = maxOf(AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), SR / 5) * 2
        val am = c.svc<AudioManager>()!!
        val src = if (am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.MIC
        val rec = AudioRecord.Builder().setAudioSource(src)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(recBuf).build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); throw IllegalStateException("AudioRecord init failed") }
        if (mic != null) rec.setPreferredDevice(mic)
        val pcm = tone(freq, 1200, 0.6)
        val trk = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build()
        try {
            trk.write(pcm, 0, pcm.size)
            if (out != null) trk.setPreferredDevice(out)
            val total = SR * 3
            val data = ShortArray(total)
            rec.startRecording()
            var n = 0
            var toneStart = -1
            while (n < total) {
                val got = rec.read(data, n, minOf(2400, total - n))
                if (got <= 0) break
                n += got
                if (toneStart < 0 && n >= SR * 8 / 10) { trk.play(); toneStart = n }
            }
            rec.stop()
            if (n < SR) throw IllegalStateException("recorded only $n samples")
            val baseFrom = SR / 5; val baseTo = SR * 7 / 10
            val tFrom = toneStart + SR * 3 / 10; val tTo = minOf(n, toneStart + SR * 11 / 10)
            val pb = power(data, baseFrom, baseTo, freq); val pt = power(data, tFrom, tTo, freq)
            val snr = 10 * log10((pt + 1e-15) / (pb + 1e-15))
            r.v("${prefix}routed_to", trk.routedDevice?.let { devType(it.type) })
            r.v("${prefix}mic", rec.routedDevice?.let { devType(it.type) + (it.address.takeIf { a -> a.isNotEmpty() }?.let { a -> " ($a)" } ?: "") })
            r.v("${prefix}source", if (src == MediaRecorder.AudioSource.UNPROCESSED) "unprocessed" else "mic")
            r.v("${prefix}silence_dbfs", round1(rmsDb(data, baseFrom, baseTo)))
            r.v("${prefix}tone_dbfs", round1(rmsDb(data, tFrom, tTo)))
            r.v("${prefix}tone_snr_db", round1(snr))
            return snr
        } finally {
            try { trk.stop() } catch (_: Throwable) {}
            trk.release(); rec.release()
        }
    }

    /** Raises the stream volume to at least 50% for the test (restored afterwards). */
    private fun ensureVolume(c: Ctx, stream: Int) {
        val am = c.svc<AudioManager>()!!
        val cur = am.getStreamVolume(stream); val max = am.getStreamMaxVolume(stream)
        val want = (max + 1) / 2
        if (cur < want) {
            am.setStreamVolume(stream, want, 0)
            c.onRestore("volume stream $stream") { am.setStreamVolume(stream, cur, 0) }
        }
    }

    private fun loopback() = check("audio.loopback", "Speaker -> mic loopback", Mode.SEQUENTIAL, 40_000) { c, s ->
        c.needPerm(Manifest.permission.RECORD_AUDIO)
        val am = c.svc<AudioManager>()!!
        val spk = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?: throw SkipException("no builtin speaker")
        val mics = am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        if (mics.isEmpty()) throw SkipException("no builtin mic")
        val stream = AudioManager.STREAM_MUSIC
        ensureVolume(c, stream)
        val snr = loop(c, spk, mics.first(), AudioAttributes.USAGE_MEDIA, 1500.0, s.main)
        // Extra mics (e.g. top / back) when the HAL exposes them as separate devices.
        var worst = snr
        mics.drop(1).forEachIndexed { i, m ->
            sleepMs(200)
            val r = s.sub("audio.loopback.mic${i + 2}", "Speaker -> mic ${i + 2} loopback")
            try {
                val x = loop(c, spk, m, AudioAttributes.USAGE_MEDIA, 1500.0, r)
                worst = minOf(worst, x)
                if (x >= 12) r.pass() else r.fail("tone not detected (SNR ${round1(x)} dB)")
            } catch (t: Throwable) { r.fail("${t.javaClass.simpleName}: ${t.message}") }
        }
        s.v("mic_devices", mics.size)
        if (snr >= 12) s.pass() else s.fail("tone not detected through mic (SNR ${round1(snr)} dB; speaker or mic dead, or muted)")
    }

    private fun earpiece() = check("audio.earpiece", "Earpiece routing", Mode.SEQUENTIAL, 30_000) { c, s ->
        c.needPerm(Manifest.permission.RECORD_AUDIO)
        val am = c.svc<AudioManager>()!!
        val ear = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            ?: throw SkipException("no earpiece device")
        val mic = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val oldMode = am.mode
        try {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            val ok = am.setCommunicationDevice(ear)
            sleepMs(400)
            s.v("set_device_accepted", ok)
            s.v("active_device", am.communicationDevice?.let { devType(it.type) })
            if (!ok || am.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) { s.fail("could not route to earpiece"); return@check }
            val snr = loop(c, ear, mic, AudioAttributes.USAGE_VOICE_COMMUNICATION, 1000.0, s.main)
            if (snr >= 8) s.pass() else s.user("routing accepted but earpiece tone not picked up by mic (SNR ${round1(snr)} dB) - listen at the earpiece")
        } finally {
            am.clearCommunicationDevice()
            am.mode = oldMode
        }
    }
}
