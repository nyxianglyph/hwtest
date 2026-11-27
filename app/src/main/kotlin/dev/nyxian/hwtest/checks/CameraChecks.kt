package dev.nyxian.hwtest.checks

import android.Manifest
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import dev.nyxian.hwtest.CheckDef
import dev.nyxian.hwtest.Ctx
import dev.nyxian.hwtest.Mode
import dev.nyxian.hwtest.Result
import dev.nyxian.hwtest.check
import dev.nyxian.hwtest.round1
import dev.nyxian.hwtest.sleepMs
import dev.nyxian.hwtest.waitMs
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

object CameraChecks {

    fun all(): List<CheckDef> = listOf(cameras())

    private val capNames = mapOf(
        0 to "backward_compatible", 1 to "manual_sensor", 2 to "manual_post_processing", 3 to "raw", 4 to "private_reprocessing",
        5 to "read_sensor_settings", 6 to "burst_capture", 7 to "yuv_reprocessing", 8 to "depth_output", 9 to "constrained_high_speed_video",
        10 to "motion_tracking", 11 to "logical_multi_camera", 12 to "monochrome", 13 to "secure_image_data", 14 to "system_camera",
        15 to "offline_processing", 16 to "ultra_high_resolution_sensor", 17 to "remosaic_reprocessing", 18 to "dynamic_range_ten_bit",
        19 to "stream_use_case", 20 to "color_space_profiles",
    )

    private fun level(l: Int?) = when (l) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "legacy"; CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "limited"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "full"; CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "level_3"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "external"; else -> "$l"
    }

    private fun facing(f: Int?) = when (f) { 0 -> "front"; 1 -> "back"; 2 -> "external"; else -> "$f" }

    private fun describe(ch: CameraCharacteristics): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["facing"] = facing(ch.get(CameraCharacteristics.LENS_FACING))
        m["level"] = level(ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))
        m["capabilities"] = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.map { capNames[it] ?: "$it" }
        ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let { m["sensor_mp"] = round1(it.width * it.height / 1e6); m["sensor_px"] = "${it.width}x${it.height}" }
        ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)?.let { m["sensor_max_res_px"] = "${it.width}x${it.height}" }
        m["focal_mm"] = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.map { round1(it.toDouble()) }
        m["apertures"] = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.map { round1(it.toDouble()) }
        m["ois"] = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.any { it == 1 }
        m["video_stabilization"] = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList()
        m["flash"] = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
        m["af_modes"] = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.size
        m["zoom_ratio"] = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { "${round1(it.lower.toDouble())}-${round1(it.upper.toDouble())}" }
        m["fps_ranges"] = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.map { "${it.lower}-${it.upper}" }
        m["physical_ids"] = ch.physicalCameraIds.sorted()
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        m["jpeg_max"] = map?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }?.toString()
        m["raw"] = map?.outputFormats?.contains(ImageFormat.RAW_SENSOR)
        m["high_speed_sizes"] = try { map?.highSpeedVideoSizes?.map { sz -> "$sz@" + map.getHighSpeedVideoFpsRangesFor(sz).maxOf { it.upper } } } catch (_: Throwable) { null }
        ch.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.let { p ->
            m["dynamic_range"] = p.supportedProfiles.mapNotNull {
                when (it) {
                    DynamicRangeProfiles.STANDARD -> null; DynamicRangeProfiles.HLG10 -> "hlg10"; DynamicRangeProfiles.HDR10 -> "hdr10"
                    DynamicRangeProfiles.HDR10_PLUS -> "hdr10+"; else -> if (it >= DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF) "dolby_vision" else "$it"
                }
            }.distinct()
        }
        m["timestamp_source"] = if (ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == 1) "realtime" else "unknown"
        return m
    }

    private fun cameras() = check("camera", "Cameras", Mode.SEQUENTIAL, 300_000) { c, s ->
        if (!c.feature("android.hardware.camera.any")) { s.skip("no camera"); return@check }
        c.needPerm(Manifest.permission.CAMERA)
        val cm = c.svc<CameraManager>()!!
        val ids = cm.cameraIdList.toList()
        s.v("ids", ids)
        s.v("concurrent_sets", try { cm.concurrentCameraIds.map { it.sorted() } } catch (_: Throwable) { null })
        s.v("feature_flash", c.feature("android.hardware.camera.flash"))
        if (ids.isEmpty()) { s.fail("camera feature declared but no camera ids"); return@check }
        val failures = ArrayList<String>()
        for (id in ids) {
            val ch = cm.getCameraCharacteristics(id)
            val info = s.sub("camera.$id", "Camera $id (${facing(ch.get(CameraCharacteristics.LENS_FACING))})")
            for ((k, v) in describe(ch)) info.v(k, v)
            // Physical sub-cameras of a logical camera: short description only.
            val phys = ch.physicalCameraIds.sorted()
            if (phys.isNotEmpty()) {
                info.v("physical", phys.associateWith { pid ->
                    try { val pc = cm.getCameraCharacteristics(pid); mapOf("focal_mm" to pc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.let { round1(it.toDouble()) },
                        "sensor_mp" to pc.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let { round1(it.width * it.height / 1e6) }) } catch (t: Throwable) { "unreadable" }
                })
            }
            info.pass()
            c.log("   camera $id: ${facing(ch.get(CameraCharacteristics.LENS_FACING))}, ${describe(ch)["sensor_mp"]} MP — still, video, torch")
            val still = s.sub("camera.$id.still", "Camera $id still capture")
            try { stillCapture(c, cm, id, ch, still) } catch (t: Throwable) { still.fail("${t.javaClass.simpleName}: ${t.message}") }
            if (still.status == dev.nyxian.hwtest.Status.FAIL) failures += "camera $id still"
            val vid = s.sub("camera.$id.video", "Camera $id video")
            try { video(c, cm, id, ch, vid) } catch (t: Throwable) { vid.fail("${t.javaClass.simpleName}: ${t.message}") }
            if (vid.status == dev.nyxian.hwtest.Status.FAIL) failures += "camera $id video"
            if (ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                val torch = s.sub("camera.$id.torch", "Camera $id flash (torch)")
                try { torch(c, cm, id, torch) } catch (t: Throwable) { torch.fail("${t.javaClass.simpleName}: ${t.message}") }
                if (torch.status == dev.nyxian.hwtest.Status.FAIL) failures += "camera $id torch"
            }
        }
        if (failures.isEmpty()) s.pass() else s.fail(failures.joinToString())
    }

    private class Cam(val dev: CameraDevice, val thread: HandlerThread) {
        fun close() { try { dev.close() } catch (_: Throwable) {}; thread.quitSafely() }
    }

    private fun open(cm: CameraManager, id: String): Cam {
        val th = HandlerThread("cam-$id").apply { start() }
        val h = Handler(th.looper)
        val l = CountDownLatch(1)
        var dev: CameraDevice? = null
        var err: String? = null
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) { dev = d; l.countDown() }
            override fun onDisconnected(d: CameraDevice) { err = "disconnected"; d.close(); l.countDown() }
            override fun onError(d: CameraDevice, e: Int) { err = "error $e"; d.close(); l.countDown() }
        }, h)
        if (!l.waitMs(8_000)) { th.quitSafely(); throw IllegalStateException("open timeout") }
        val d = dev ?: run { th.quitSafely(); throw IllegalStateException("open failed: $err") }
        return Cam(d, th)
    }

    private fun session(cam: Cam, outs: List<Surface>): CameraCaptureSession {
        val l = CountDownLatch(1)
        var ses: CameraCaptureSession? = null
        val h = Handler(cam.thread.looper)
        val ex = Executor { h.post(it) }
        cam.dev.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs.map { OutputConfiguration(it) }, ex,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { ses = s; l.countDown() }
                override fun onConfigureFailed(s: CameraCaptureSession) { l.countDown() }
            }))
        if (!l.waitMs(8_000)) throw IllegalStateException("session configure timeout")
        return ses ?: throw IllegalStateException("session configure failed")
    }

    private fun stillCapture(c: Ctx, cm: CameraManager, id: String, ch: CameraCharacteristics, r: Result) {
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val jpeg = map.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height } ?: run { r.fail("no JPEG sizes"); return }
        val yuvSize = map.getOutputSizes(ImageFormat.YUV_420_888)?.filter { it.width <= 1280 && it.height <= 960 }?.maxByOrNull { it.width * it.height } ?: Size(640, 480)
        val t0 = SystemClock.elapsedRealtime()
        val cam = open(cm, id)
        r.v("open_ms", SystemClock.elapsedRealtime() - t0)
        val h = Handler(cam.thread.looper)
        val prev = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 4)
        val jr = ImageReader.newInstance(jpeg.width, jpeg.height, ImageFormat.JPEG, 2)
        val frames = AtomicInteger()
        var firstFrameMs = -1L
        prev.setOnImageAvailableListener({ rd -> rd.acquireLatestImage()?.close(); if (frames.incrementAndGet() == 1) firstFrameMs = SystemClock.elapsedRealtime() - t0 }, h)
        val got = CountDownLatch(1)
        var bytes: ByteArray? = null
        jr.setOnImageAvailableListener({ rd -> rd.acquireNextImage()?.use { img -> val b = img.planes[0].buffer; bytes = ByteArray(b.remaining()).also { b.get(it) } }; got.countDown() }, h)
        try {
            val ses = session(cam, listOf(prev.surface, jr.surface))
            val pr = cam.dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(prev.surface) }
            ses.setRepeatingRequest(pr.build(), null, h)
            val p0 = SystemClock.elapsedRealtime()
            sleepMs(1500)
            val previewFps = frames.get() * 1000.0 / (SystemClock.elapsedRealtime() - p0)
            r.v("preview_size", yuvSize.toString())
            r.v("preview_fps", round1(previewFps))
            r.v("first_frame_ms", firstFrameMs)
            val cr = cam.dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply { addTarget(jr.surface); set(CaptureRequest.JPEG_QUALITY, 90.toByte()) }
            val c0 = SystemClock.elapsedRealtime()
            ses.capture(cr.build(), null, h)
            if (!got.waitMs(10_000)) { r.fail("no JPEG within 10 s (preview ${frames.get()} frames)"); return }
            r.v("capture_ms", SystemClock.elapsedRealtime() - c0)
            val b = bytes
            r.v("jpeg_size", jpeg.toString())
            r.v("jpeg_kb", (b?.size ?: 0) / 1024)
            if (b != null) {
                val bm = BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = 16 })
                if (bm != null) {
                    var sum = 0L; var n = 0
                    for (y in 0 until bm.height step 4) for (x in 0 until bm.width step 4) { val p = bm.getPixel(x, y); sum += ((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10; n++ }
                    r.v("mean_luma", if (n > 0) sum / n else null)
                    r.v("decoded", "${bm.width * 16}x${bm.height * 16}")
                    bm.recycle()
                } else r.v("decoded", false)
            }
            try { ses.stopRepeating(); ses.close() } catch (_: Throwable) {}
            when {
                frames.get() == 0 -> r.fail("no preview frames")
                b == null || b.size < 10_000 -> r.fail("JPEG empty or tiny (${b?.size ?: 0} bytes)")
                else -> r.pass()
            }
        } finally {
            cam.close(); prev.close(); jr.close()
        }
    }

    private fun video(c: Ctx, cm: CameraManager, id: String, ch: CameraCharacteristics, r: Result) {
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val size = Size(1920, 1080)
        val sizes = map.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
        if (size !in sizes) { r.skip("1080p not offered (max ${sizes.maxByOrNull { it.width * it.height }})"); return }
        val minDur = map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
        val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val r60 = ranges.firstOrNull { it.lower == 60 && it.upper == 60 } ?: ranges.firstOrNull { it.upper == 60 }
        val can60 = r60 != null && minDur in 1..17_000_000
        val fps = if (can60) 60 else 30
        val range = if (can60) r60!! else ranges.firstOrNull { it.lower == 30 && it.upper == 30 } ?: ranges.firstOrNull { it.upper == 30 } ?: Range(15, 30)
        r.v("offers_1080p60", can60)
        r.v("target_fps", fps)
        val file = File(c.app.cacheDir, "hwtest-cam$id.mp4")
        val rec = MediaRecorder(c.app)
        var cam: Cam? = null
        try {
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setVideoSize(size.width, size.height)
            rec.setVideoFrameRate(fps)
            rec.setVideoEncodingBitRate(if (fps == 60) 24_000_000 else 16_000_000)
            rec.setOutputFile(file)
            rec.prepare()
            cam = open(cm, id)
            val h = Handler(cam.thread.looper)
            val ses = session(cam, listOf(rec.surface))
            val req = cam.dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(rec.surface); set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            }
            ses.setRepeatingRequest(req.build(), null, h)
            rec.start()
            sleepMs(3_500)
            rec.stop()
            try { ses.stopRepeating(); ses.close() } catch (_: Throwable) {}
        } finally {
            try { rec.release() } catch (_: Throwable) {}
            cam?.close()
        }
        try {
            val ext = MediaExtractor()
            ext.setDataSource(file.path)
            val track = (0 until ext.trackCount).firstOrNull { ext.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            if (track == null) { r.fail("no video track in recording"); return }
            ext.selectTrack(track)
            val ts = ArrayList<Long>()
            while (true) { val t = ext.sampleTime; if (t < 0) break; ts += t; if (!ext.advance()) break }
            ext.release()
            ts.sort()
            val measured = if (ts.size > 2) (ts.size - 1) * 1e6 / (ts.last() - ts.first()) else 0.0
            r.v("frames", ts.size)
            r.v("measured_fps", round1(measured))
            r.v("file_kb", file.length() / 1024)
            when {
                ts.size < 10 -> r.fail("recording has ${ts.size} frames")
                measured < fps * 0.85 -> r.fail("frame rate ${round1(measured)} < ${fps} target")
                !can60 -> r.pass("1080p60 not offered; recorded 1080p$fps")
                else -> r.pass()
            }
        } finally { file.delete() }
    }

    private fun torch(c: Ctx, cm: CameraManager, id: String, r: Result) {
        val state = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val cb = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cid: String, enabled: Boolean) { if (cid == id) state.set(enabled) }
        }
        cm.registerTorchCallback(cb, c.cb)
        try {
            sleepMs(300) // initial callback reports the current state
            cm.setTorchMode(id, true)
            val okOn = dev.nyxian.hwtest.waitUntil(3_000, 50) { state.get() == true }
            sleepMs(300)
            cm.setTorchMode(id, false)
            val okOff = dev.nyxian.hwtest.waitUntil(3_000, 50) { state.get() == false }
            r.v("on", okOn); r.v("off", okOff)
            r.expect(okOn && okOff, "torch state change not reported (on=$okOn off=$okOff)")
        } finally {
            try { cm.setTorchMode(id, false) } catch (_: Throwable) {}
            cm.unregisterTorchCallback(cb)
        }
    }
}
