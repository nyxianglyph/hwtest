package dev.nyxian.hwtest

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object Report {
    const val SCHEMA = 1

    fun deviceInfo(ctx: Ctx): JSONObject {
        val d = JSONObject()
        d.put("manufacturer", Build.MANUFACTURER)
        d.put("brand", Build.BRAND)
        d.put("model", Build.MODEL)
        d.put("device", Build.DEVICE)
        d.put("product", Build.PRODUCT)
        d.put("board", Build.BOARD)
        d.put("hardware", Build.HARDWARE)
        d.put("soc", "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim())
        d.put("android", Build.VERSION.RELEASE)
        d.put("sdk", Build.VERSION.SDK_INT)
        d.put("sdk_full", if (Build.VERSION.SDK_INT >= 36) Build.VERSION.SDK_INT_FULL else Build.VERSION.SDK_INT)
        d.put("security_patch", Build.VERSION.SECURITY_PATCH)
        d.put("build_id", Build.ID)
        d.put("build_display", Build.DISPLAY)
        d.put("build_type", Build.TYPE)
        d.put("build_tags", Build.TAGS)
        d.put("incremental", Build.VERSION.INCREMENTAL)
        d.put("fingerprint", Build.FINGERPRINT)
        d.put("kernel", System.getProperty("os.version"))
        d.put("vendor_fingerprint", Priv.getprop("ro.vendor.build.fingerprint"))
        d.put("vendor_patch", Priv.getprop("ro.vendor.build.security_patch"))
        d.put("first_api_level", Priv.getprop("ro.product.first_api_level"))
        d.put("vendor_api_level", Priv.getprop("ro.vendor.api_level"))
        d.put("rom", romName())
        d.put("radio", Build.getRadioVersion() ?: "")
        d.put("uptime_s", SystemClock.elapsedRealtime() / 1000)
        return d
    }

    private fun romName(): String {
        val keys = listOf(
            "ro.crdroid.build.version", "ro.lineage.build.version", "ro.modversion",
            "ro.mi.os.version.name", "ro.miui.ui.version.name", "ro.build.version.oplusrom",
            "ro.build.version.emui", "ro.build.version.oneui",
        )
        val parts = keys.mapNotNull { k -> Priv.getprop(k).takeIf { it.isNotEmpty() }?.let { "${k.removePrefix("ro.")}=$it" } }
        return parts.joinToString(" ")
    }

    fun toJson(ctx: Ctx, results: List<Result>, startedAt: Long, durationMs: Long, restore: List<String>, appVersion: String): JSONObject {
        val o = JSONObject()
        o.put("schema", SCHEMA)
        o.put("app", "hwtest")
        o.put("app_version", appVersion)
        o.put("started", iso(startedAt))
        o.put("duration_s", round1(durationMs / 1000.0))
        o.put("device", deviceInfo(ctx))
        o.put("privilege", JSONObject().put("tier", ctx.priv.tier).put("root", ctx.priv.root).put("shell", ctx.priv.shell))
        o.put("options", JSONObject()
            .put("interactive", ctx.opts.interactive).put("biometric_prompt", ctx.opts.biometricPrompt)
            .put("disruptive", ctx.opts.disruptive).put("mobile_data", ctx.opts.mobileData))
        val sum = JSONObject()
        for (s in Status.entries) sum.put(s.label, results.count { it.status == s })
        o.put("summary", sum)
        val arr = JSONArray()
        for (r in results) {
            val j = JSONObject()
            j.put("id", r.id)
            j.put("title", r.title)
            j.put("status", (r.status ?: Status.FAIL).label)
            if (r.reason.isNotEmpty()) j.put("reason", Redact.text(r.reason))
            if (r.durationMs > 0) j.put("ms", r.durationMs)
            val vals = JSONObject()
            synchronized(r.values) { for ((k, v) in r.values) vals.put(k, toJsonValue(v)) }
            if (vals.length() > 0) j.put("values", vals)
            arr.put(j)
        }
        o.put("results", arr)
        o.put("restore", JSONArray(restore))
        return o
    }

    private fun toJsonValue(v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is String -> Redact.text(v)
        is Number, is Boolean -> v
        is Map<*, *> -> JSONObject().also { j -> v.forEach { (k, x) -> j.put(k.toString(), toJsonValue(x)) } }
        is Iterable<*> -> JSONArray().also { a -> v.forEach { a.put(toJsonValue(it)) } }
        is Array<*> -> JSONArray().also { a -> v.forEach { a.put(toJsonValue(it)) } }
        is IntArray -> JSONArray().also { a -> v.forEach { a.put(it) } }
        is LongArray -> JSONArray().also { a -> v.forEach { a.put(it) } }
        is FloatArray -> JSONArray().also { a -> v.forEach { a.put(it.toDouble()) } }
        else -> Redact.text(v.toString())
    }

    fun valueText(v: Any?): String = when (v) {
        null -> "null"
        is Map<*, *> -> v.entries.joinToString(", ", "{", "}") { "${it.key}=${valueText(it.value)}" }
        is Iterable<*> -> v.joinToString(", ", "[", "]") { valueText(it) }
        is Array<*> -> v.joinToString(", ", "[", "]") { valueText(it) }
        is IntArray -> v.joinToString(", ", "[", "]")
        is FloatArray -> v.joinToString(", ", "[", "]")
        else -> v.toString()
    }

    fun toText(json: JSONObject): String {
        val sb = StringBuilder()
        val d = json.getJSONObject("device")
        sb.append("HW Test report (schema ${json.getInt("schema")}, app ${json.getString("app_version")})\n")
        sb.append("Started: ${json.getString("started")}  duration: ${json.get("duration_s")} s  privilege: ${json.getJSONObject("privilege").getString("tier")}\n")
        sb.append("Device: ${d.optString("manufacturer")} ${d.optString("model")} (${d.optString("device")}), ${d.optString("soc")}\n")
        sb.append("Android ${d.optString("android")} (SDK ${d.opt("sdk")}), patch ${d.optString("security_patch")}, ${d.optString("build_type")}\n")
        sb.append("Build: ${d.optString("build_display")}  ${d.optString("rom")}\n")
        sb.append("Kernel: ${d.optString("kernel")}\n")
        val s = json.getJSONObject("summary")
        sb.append("Summary: " + Status.entries.joinToString("  ") { "${it.label} ${s.optInt(it.label)}" } + "\n\n")
        val res = json.getJSONArray("results")
        val fails = (0 until res.length()).map { res.getJSONObject(it) }.filter { it.getString("status") == "FAIL" }
        if (fails.isNotEmpty()) {
            sb.append("FAILED:\n")
            for (f in fails) sb.append("  ${f.getString("id")}: ${f.optString("reason")}\n")
            sb.append("\n")
        }
        for (i in 0 until res.length()) {
            val r = res.getJSONObject(i)
            sb.append(String.format(Locale.ROOT, "%-10s %-34s %s\n", r.getString("status"), r.getString("id"), r.optString("reason")))
            val v = r.optJSONObject("values") ?: continue
            for (k in v.keys()) {
                var t = v.get(k).toString()
                if (t.length > 600) t = t.substring(0, 600) + "…"
                sb.append("             $k = $t\n")
            }
        }
        val rs = json.optJSONArray("restore")
        if (rs != null && rs.length() > 0) {
            sb.append("\nRestore actions:\n")
            for (i in 0 until rs.length()) sb.append("  ${rs.getString(i)}\n")
        }
        return sb.toString()
    }

    /**
     * Public report folder: /sdcard/hwtest with all-files access, else /sdcard/Documents/hwtest
     * (apps may create files there without any permission).
     */
    fun publicDir(): File {
        val root = Environment.getExternalStorageDirectory()
        return if (Environment.isExternalStorageManager()) File(root, "hwtest")
        else File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "hwtest")
    }

    /**
     * Writes hwtest-<stamp>.json/.txt/.log plus latest.* to the public folder, and a copy to the
     * internal files dir (`adb exec-out run-as dev.nyxian.hwtest cat files/reports/latest.json`).
     * Returns the public JSON file (or the internal one if public storage failed).
     */
    fun write(c: Context, json: JSONObject, log: String): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val text = toText(json)
        val js = json.toString(2)
        var main: File? = null
        for (dir in listOf(publicDir(), File(c.filesDir, "reports"))) {
            try {
                dir.mkdirs()
                val f = File(dir, "hwtest-$stamp.json")
                f.writeText(js)
                File(dir, "hwtest-$stamp.txt").writeText(text)
                File(dir, "hwtest-$stamp.log").writeText(log)
                // latest.* may belong to a previous install (scoped storage): replace if possible.
                for ((n, body) in listOf("latest.json" to js, "latest.txt" to text, "latest.log" to log)) {
                    try { File(dir, n).apply { if (exists() && !canWrite()) delete() }.writeText(body) } catch (_: Throwable) {}
                }
                if (main == null) main = f
            } catch (_: Throwable) {}
        }
        return main ?: File(c.filesDir, "reports/latest.json")
    }

    fun iso(t: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).apply { timeZone = TimeZone.getDefault() }.format(Date(t))
}
