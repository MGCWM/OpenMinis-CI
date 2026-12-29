package com.openminis.app.sandbox.offload

import com.openminis.app.logging.AppLogger
import com.openminis.app.offload.ShizukuManager
import com.openminis.app.sandbox.NativeOffloadHandler
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Host Magisk / KernelSU `su` passthrough, with Shizuku as fallback.
 *
 * Guest `su` / `android-su` is intercepted by native_offload and executed
 * as the **host** superuser binary (`su -c …`) first. Probe and payload share ONE su invocation
 * ([SuCommand.wrapWithProbe]): only its refusal sentinel (payload
 * provably never executed) falls back to Shizuku (`sh -c`). At uid=0
 * the payload runs exactly once and
 * its result is returned as-is — inferring "elevation refused" from the
 * payload's own exit code/output could re-run a command that already ran.
 * Shizuku's own agent permission is not required — `su_cli` is the gate; Shizuku is only the
 * elevation transport. `status` / help / version skip the permission gate.
 */
class SuOffloadHandler : NativeOffloadHandler {

    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        val parsed = SuCommand.parse(request.argv)
        return when (parsed.kind) {
            SuCommand.Kind.HELP -> NativeOffloadResult(0, HELP)
            SuCommand.Kind.VERSION -> NativeOffloadResult(0, "android-su 1.1 (host Magisk/KernelSU, Shizuku fallback)\n")
            SuCommand.Kind.STATUS -> status()
            SuCommand.Kind.INVALID -> NativeOffloadResult(2, "android-su: missing command. Try `su -c id` or `android-su --help`.\n")
            SuCommand.Kind.EXEC -> {
                if (!OffloadGate.allow("su_cli", "android-su", request)) {
                    val body = JSONObject()
                        .put("error", "permission_denied")
                        .put(
                            "message",
                            "Agent is not allowed to use android-su. Open Settings → Permissions → Host su to change.",
                        )
                        .toString()
                    return NativeOffloadResult(126, body + "\n")
                }
                exec(parsed.command!!, parsed.timeoutMs)
            }
        }
    }

    private fun status(): NativeOffloadResult {
        val path = SuCommand.findSuBinary()
        val shizukuReady = ShizukuManager.isReady()
        val shizukuState = ShizukuManager.snapshot.value.state.name
        val preferred = when {
            path != null -> "host-su"
            shizukuReady -> "shizuku"
            else -> "none"
        }
        val data = JSONObject()
            .put("found", path != null)
            .put("path", path ?: JSONObject.NULL)
            .put("backend", preferred)
            .put("preferred", "host-su")
            .put("fallback", "shizuku")
            .put(
                "host_su",
                JSONObject()
                    .put("found", path != null)
                    .put("path", path ?: JSONObject.NULL),
            )
            .put(
                "shizuku",
                JSONObject()
                    .put("ready", shizukuReady)
                    .put("state", shizukuState),
            )
        if (preferred == "none") {
            data.put(
                "message",
                "No host su binary and Shizuku is not ready. Install Magisk/KernelSU, or authorize Shizuku.",
            )
            return NativeOffloadResult(1, data.toString(2) + "\n")
        }
        return NativeOffloadResult(0, data.toString(2) + "\n")
    }

    private fun exec(command: String, timeoutMs: Long): NativeOffloadResult {
        val su = SuCommand.findSuBinary()
            ?: return execViaShizuku(command, timeoutMs, "host su binary not found")
        val startedAt = System.currentTimeMillis()
        val token = java.util.UUID.randomUUID().toString()
        val (code, output) = try {
            SuCommand.runHost(listOf(su, "-c", SuCommand.wrapWithProbe(command, token)), timeoutMs)
        } catch (t: Throwable) {
            // The wrapper may already have exec'd the payload; never retry.
            AppLogger.warning(TAG, "su -c failed to run: ${t.message}")
            return NativeOffloadResult(
                1,
                "android-su: host su command failed (${t.message}); not retried via Shizuku " +
                    "because it may already have executed.\n",
            )
        }
        if (SuCommand.probeRefused(code, output, token)) {
            AppLogger.info(TAG, "host su did not reach uid=0; trying Shizuku")
            // The fallback shares the caller's timeout budget instead of
            // starting a second full one.
            val remaining = timeoutMs - (System.currentTimeMillis() - startedAt)
            if (remaining <= 0) {
                return NativeOffloadResult(124, "android-su: timed out after ${timeoutMs}ms\n")
            }
            return execViaShizuku(command, remaining, "host su refused elevation")
        }
        return NativeOffloadResult(code, output)
    }

    private fun execViaShizuku(
        command: String,
        timeoutMs: Long,
        hostReason: String,
    ): NativeOffloadResult {
        if (!ShizukuManager.isReady()) {
            val state = ShizukuManager.snapshot.value.state.name
            return NativeOffloadResult(
                1,
                "android-su: $hostReason. Shizuku fallback unavailable (state=$state). " +
                    "Install Magisk/KernelSU, or authorize Shizuku in Settings → Permissions.\n",
            )
        }
        val r = ShizukuManager.runProcess(arrayOf("sh", "-c", command), timeoutMs = timeoutMs)
        val body = r.combined.let { if (it.endsWith("\n") || it.isEmpty()) it else it + "\n" }
        return NativeOffloadResult(r.exitCode, body)
    }

    companion object {
        private const val TAG = "SuOffload"
        private const val HELP = """android-su — privileged host command (Magisk/KernelSU, then Shizuku)

This is NOT the guest fake-root inside PRoot. Prefers the device's real
`su` binary (`su -c <command>`). If that binary is missing or Magisk
denies elevation, retries the same command via Shizuku when it is ready.

Usage:
  su -c <command>                 privileged host command
  android-su -c <command>         same
  android-su exec <command>       same (joins remaining argv)
  android-su status               host su + Shizuku readiness (no Magisk prompt)
  android-su --help

Options:
  --timeout <seconds>             kill the host process after N seconds (default 60)

Examples:
  su -c id
  su -c 'ls /data'
  android-su exec getprop ro.build.version.release
"""
    }
}

/** Pure command parser + host su locator, unit-tested without a device. */
internal object SuCommand {
    enum class Kind { HELP, VERSION, STATUS, EXEC, INVALID }

    data class Parsed(
        val kind: Kind,
        val command: String? = null,
        val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    )

    const val DEFAULT_TIMEOUT_MS = 60_000L

    val SU_CANDIDATES: List<String> = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/debug_ramdisk/su",
        "/system/bin/ksu",
        "/system/xbin/ksu",
    )

    fun parse(argv: List<String>): Parsed {
        val args = argv.drop(1)
        if (args.isEmpty()) return Parsed(Kind.HELP)
        var timeoutMs = DEFAULT_TIMEOUT_MS
        var i = 0
        while (i < args.size) {
            when (val a = args[i]) {
                "-h", "--help", "help" -> return Parsed(Kind.HELP, timeoutMs = timeoutMs)
                "--version", "version" -> return Parsed(Kind.VERSION, timeoutMs = timeoutMs)
                "status", "ping" -> return Parsed(Kind.STATUS, timeoutMs = timeoutMs)
                "--timeout" -> {
                    val secs = args.getOrNull(i + 1)?.toLongOrNull()
                    if (secs != null && secs > 0) timeoutMs = secs * 1000L
                    i += 2
                    continue
                }
                "-c", "--command" -> {
                    val cmd = args.getOrNull(i + 1)
                    return if (cmd.isNullOrBlank()) Parsed(Kind.INVALID, timeoutMs = timeoutMs)
                    else Parsed(Kind.EXEC, command = cmd, timeoutMs = timeoutMs)
                }
                "exec" -> {
                    val cmd = args.drop(i + 1).joinToString(" ").trim()
                    return if (cmd.isEmpty()) Parsed(Kind.INVALID, timeoutMs = timeoutMs)
                    else Parsed(Kind.EXEC, command = cmd, timeoutMs = timeoutMs)
                }
                else -> {
                    if (a.startsWith("-")) {
                        i++
                        continue
                    }
                    val cmd = args.drop(i).joinToString(" ").trim()
                    return if (cmd.isEmpty()) Parsed(Kind.INVALID, timeoutMs = timeoutMs)
                    else Parsed(Kind.EXEC, command = cmd, timeoutMs = timeoutMs)
                }
            }
        }
        return Parsed(Kind.INVALID, timeoutMs = timeoutMs)
    }

    fun findSuBinary(): String? {
        for (path in SU_CANDIDATES) {
            val f = File(path)
            if (f.exists() && f.canExecute()) return path
        }
        return try {
            val proc = ProcessBuilder("/system/bin/sh", "-c", "command -v su").start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                return null
            }
            out.takeIf { it.isNotEmpty() && File(it).canExecute() }
        } catch (_: Throwable) {
            null
        }
    }

    /** Cap on captured host-su output; excess is drained and discarded. */
    const val MAX_OUTPUT_BYTES = 1_048_576

    fun runHost(argv: List<String>, timeoutMs: Long): Pair<Int, String> {
        val pb = ProcessBuilder(argv)
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val buf = ByteArrayOutputStream()
        var totalBytes = 0L
        val reader = Thread {
            try {
                // [audit-33] Drain fully (a full pipe would block the child)
                // but retain only the first MAX_OUTPUT_BYTES — an unbounded
                // buffer let `su -c 'yes'` OOM the app.
                val chunk = ByteArray(8192)
                while (true) {
                    val n = proc.inputStream.read(chunk)
                    if (n < 0) break
                    totalBytes += n
                    val room = MAX_OUTPUT_BYTES - buf.size()
                    if (room > 0) buf.write(chunk, 0, minOf(n, room))
                }
            } catch (_: Throwable) {
            }
        }
        reader.isDaemon = true
        reader.start()
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            reader.join(1_000)
            return 124 to "android-su: timed out after ${timeoutMs}ms\n"
        }
        reader.join(1_000)
        var text = buf.toString(Charsets.UTF_8.name())
        if (totalBytes > MAX_OUTPUT_BYTES) {
            if (!text.endsWith("\n")) text += "\n"
            text += "[android-su: output truncated at $MAX_OUTPUT_BYTES bytes; $totalBytes bytes total]\n"
        }
        return proc.exitValue() to text
    }

    /** Exit code the probe wrapper uses when uid != 0 (payload not run). */
    const val PROBE_REFUSED_EXIT = 125

    /**
     * One su invocation that probes uid and, only at uid=0, execs the
     * payload. At any other uid it prints a per-invocation random sentinel
     * and exits [PROBE_REFUSED_EXIT] without touching the payload - the
     * one outcome where the Shizuku fallback is provably not a second
     * execution. The random sentinel means payload output cannot forge a
     * refusal (it does not know the token when the command was written).
     * Sharing one invocation also means a Magisk "allow once" grant is
     * spent on the payload, not on a throwaway probe.
     */
    fun wrapWithProbe(command: String, token: String): String {
        val quoted = "'" + command.replace("'", "'\''") + "'"
        return "if [ \"\$(/system/bin/id -u 2>/dev/null)\" != \"0\" ]; then " +
            "echo \"__minis_su_refused_$token\"; exit $PROBE_REFUSED_EXIT; fi; " +
            "exec /system/bin/sh -c $quoted"
    }

    /** True only for the wrapper's own refusal: sentinel + refusal code. */
    fun probeRefused(exitCode: Int, output: String, token: String): Boolean =
        exitCode == PROBE_REFUSED_EXIT && output.contains("__minis_su_refused_$token")
}
