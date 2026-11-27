package dev.nyxian.hwtest

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * adb entry point:
 *   adb shell am instrument -w [-e interactive false] [-e only wifi,bt] dev.nyxian.hwtest/.HwInstrumentation
 * Grants the app's runtime permissions, gives the checks a shell-uid command channel (UiAutomation),
 * starts [MainActivity] with autorun, waits for the report and prints a summary.
 */
class HwInstrumentation : Instrumentation() {
    private var args: Bundle = Bundle()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        args = arguments ?: Bundle()
        start()
    }

    private fun sh(ui: android.app.UiAutomation, cmd: String) {
        try { android.os.ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(cmd)).use { it.readBytes() } } catch (_: Throwable) {}
    }

    override fun onStart() {
        super.onStart()
        val out = Bundle()
        try {
            val ui = uiAutomation
            Global.ui = ui
            val ctx = targetContext
            val pkg = ctx.packageName
            val req = ctx.packageManager.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
            for (p in req) try { ui.grantRuntimePermission(pkg, p) } catch (_: Throwable) {}
            // All-files access so reports can go to /sdcard/hwtest (app's own permission only).
            sh(ui, "appops set $pkg MANAGE_EXTERNAL_STORAGE allow")
            sh(ui, "input keyevent KEYCODE_WAKEUP")
            val done = CountDownLatch(1)
            Global.done = done
            val i = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("autorun", true)
            for (k in args.keySet()) {
                if (k in setOf("class", "debug", "listener")) continue
                i.putExtra(k, args.get(k)?.toString())
            }
            startActivitySync(i)
            val timeoutMin = args.getString("timeout_min")?.toLongOrNull() ?: 20
            val ok = done.await(timeoutMin, TimeUnit.MINUTES)
            out.putString("summary", Global.summary)
            out.putString("fails", Global.fails)
            out.putString("report", Global.reportPath)
            out.putString(REPORT_KEY_STREAMRESULT, if (ok) "HWTEST DONE ${Global.summary}\nFAIL: ${Global.fails}\nREPORT: ${Global.reportPath}\n" else "HWTEST TIMEOUT\n")
            finish(if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED, out)
        } catch (t: Throwable) {
            out.putString(REPORT_KEY_STREAMRESULT, "HWTEST ERROR ${t.javaClass.simpleName}: ${t.message}\n")
            finish(Activity.RESULT_CANCELED, out)
        } finally {
            Global.ui = null
        }
    }
}
