package dev.nyxian.hwtest

import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Privileged command execution.
 *  - root:  `su -c <cmd>` (KernelSU / Magisk), shell syntax allowed.
 *  - shell: UiAutomation.executeShellCommand (only when started via `am instrument`);
 *           runs as uid 2000, NO shell syntax (no pipes, no redirects) - filter in Kotlin.
 * Commands passed to [run] therefore must not use pipes or redirects.
 */
class Priv(private val ui: UiAutomation?, private val logger: ((String) -> Unit)? = null) {
    @Volatile var root = false
        private set
    @Volatile var rootProbed = false
        private set
    val shell: Boolean get() = ui != null
    val any: Boolean get() = root || shell
    val tier: String get() = when { root -> "root"; shell -> "shell"; else -> "none" }

    fun probeRoot(timeoutMs: Long = 20_000) {
        if (rootProbed) return
        rootProbed = true
        val out = try { execProcess(listOf("su", "-c", "id"), timeoutMs) } catch (_: Throwable) { null }
        root = out?.contains("uid=0") == true
    }

    /** Runs [cmd] with the best tier available; null if no tier or failure. */
    private fun note(tier: String, cmd: String) { logger?.invoke("   $ $cmd  [$tier]") }

    fun run(cmd: String, timeoutMs: Long = 20_000, maxBytes: Int = 8 shl 20): String? = when {
        root -> { note("root", cmd); try { execProcess(listOf("su", "-c", cmd), timeoutMs, maxBytes) } catch (_: Throwable) { null } }
        ui != null -> { note("shell", cmd); try { execUi(cmd, timeoutMs, maxBytes) } catch (_: Throwable) { null } }
        else -> null
    }

    /** Root-only command. */
    fun runRoot(cmd: String, timeoutMs: Long = 20_000, maxBytes: Int = 8 shl 20): String? =
        if (!root) null else { note("root", cmd); try { execProcess(listOf("su", "-c", cmd), timeoutMs, maxBytes) } catch (_: Throwable) { null } }

    /** Runs [cmd] as shell uid even if root exists (needed for shell-only behaviour); falls back to root. */
    fun runShellFirst(cmd: String, timeoutMs: Long = 20_000): String? =
        (if (ui != null) { note("shell", cmd); try { execUi(cmd, timeoutMs, 8 shl 20) } catch (_: Throwable) { null } } else null)
            ?: runRoot(cmd, timeoutMs)

    /** Reads a file directly, falling back to a privileged `cat`. */
    fun readFile(path: String): String? {
        try {
            val f = File(path)
            if (f.canRead()) return f.readText()
        } catch (_: Throwable) {}
        return run("cat $path", 5_000)
    }

    /** Runs [block] with the shell's permissions adopted (instrumentation only). */
    fun <T> withShellPermissions(vararg perms: String, block: () -> T): T? {
        val u = ui ?: return null
        synchronized(this) {
            return try {
                if (perms.isEmpty()) u.adoptShellPermissionIdentity() else u.adoptShellPermissionIdentity(*perms)
                block()
            } finally {
                try { u.dropShellPermissionIdentity() } catch (_: Throwable) {}
            }
        }
    }

    private fun execUi(cmd: String, timeoutMs: Long, maxBytes: Int): String? {
        val u = ui ?: return null
        val pfd = u.executeShellCommand(cmd)
        return readWithTimeout(ParcelFileDescriptor.AutoCloseInputStream(pfd), timeoutMs, maxBytes) { pfd.close() }
    }

    companion object {
        fun execProcess(args: List<String>, timeoutMs: Long, maxBytes: Int = 8 shl 20): String? {
            val p = ProcessBuilder(args).redirectErrorStream(false).start()
            p.outputStream.close()
            // Drain stderr so the process never blocks on a full pipe.
            Thread { try { p.errorStream.readBytes() } catch (_: Throwable) {} }.apply { isDaemon = true }.start()
            val out = readWithTimeout(p.inputStream, timeoutMs, maxBytes) { p.destroyForcibly() }
            if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
            return out
        }

        /** Unprivileged command (getprop, uname...). */
        fun sh(vararg args: String, timeoutMs: Long = 5_000): String? =
            try { execProcess(args.toList(), timeoutMs) } catch (_: Throwable) { null }

        fun getprop(name: String): String = sh("getprop", name)?.trim().orEmpty()

        private fun readWithTimeout(ins: InputStream, timeoutMs: Long, maxBytes: Int, kill: () -> Unit): String? {
            val buf = ByteArrayOutputStream()
            var err: Throwable? = null
            val t = Thread {
                try {
                    val b = ByteArray(65536)
                    while (true) {
                        val n = ins.read(b)
                        if (n < 0) break
                        if (buf.size() < maxBytes) buf.write(b, 0, minOf(n, maxBytes - buf.size()))
                    }
                } catch (e: Throwable) { err = e } finally { try { ins.close() } catch (_: Throwable) {} }
            }
            t.isDaemon = true
            t.start()
            t.join(timeoutMs)
            if (t.isAlive) { try { kill() } catch (_: Throwable) {}; t.join(1000) }
            if (err != null && buf.size() == 0) return null
            return buf.toString(Charsets.UTF_8.name())
        }
    }
}
