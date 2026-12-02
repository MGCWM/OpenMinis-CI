package com.openminis.app.sandbox.offload

import android.content.Context
import com.openminis.app.agent.AuditRecorder
import com.openminis.app.sandbox.NativeOffloadHandler
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * [fix41] `minis-audit` — read the per-session audit log written by
 * [AuditRecorder]: one compact line per tool call the agent executed
 * (what, when, ok/fail, how long), without the transcript's bulk.
 *
 *   minis-audit show [--session <id>] [--limit N] [--tool <name>]
 *       The calling session's audit by default; newest N (default 50),
 *       printed oldest → newest.
 *   minis-audit list
 *       Sessions that have an audit log, with entry counts.
 *
 * Read-only by design: there is intentionally no way to edit or clear
 * the log from inside the sandbox.
 */
class AuditOffloadHandler(private val context: Context) : NativeOffloadHandler {

    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        val args = OffloadArgs(request.argv.drop(1))
        if (args.hasFlag("h", "help")) {
            return NativeOffloadResult(0, OffloadOutput.formatBody(HELP_TEXT, args) + "\n")
        }
        val sub = args.positional.firstOrNull() ?: "show"
        return try {
            when (sub) {
                "show" -> show(args, request.sessionId)
                "list" -> list(args)
                else -> NativeOffloadResult(
                    2,
                    OffloadOutput.formatBody(
                        "Unknown command '$sub'. Valid: show, list. Use --help for details.", args,
                    ) + "\n",
                )
            }
        } catch (e: Throwable) {
            NativeOffloadResult(1, "minis-audit error: ${e.message}\n")
        }
    }

    private fun show(args: OffloadArgs, callerSessionId: String?): NativeOffloadResult {
        val sessionId = args.get("session") ?: callerSessionId
            ?: return NativeOffloadResult(
                2,
                "No session: pass --session <id> (this call did not come from a chat session).\n",
            )
        val limit = (args.getInt("limit") ?: 50).coerceIn(1, 1000)
        val toolFilter = args.get("tool")
        val all = AuditRecorder.read(sessionId)
        val filtered = if (toolFilter.isNullOrBlank()) all else all.filter {
            it.optString("tool") == toolFilter
        }
        if (filtered.isEmpty()) {
            return NativeOffloadResult(
                0,
                OffloadOutput.formatBody(
                    "No audit entries for session $sessionId" +
                        (if (toolFilter.isNullOrBlank()) "." else " with tool=$toolFilter."),
                    args,
                ) + "\n",
            )
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val body = buildString {
            append("Audit for session $sessionId — ${filtered.size} entries")
            if (filtered.size > limit) append(", showing the newest $limit")
            append(":\n")
            for (e in filtered.takeLast(limit)) {
                append(fmt.format(Date(e.optLong("ts"))))
                append(" · ").append(e.optString("tool"))
                append(" · ").append(if (e.optBoolean("ok")) "OK" else "FAIL")
                append(" · ").append(e.optLong("ms")).append("ms")
                val digest = e.optString("digest")
                if (digest.isNotBlank()) append(" · ").append(digest)
                append('\n')
            }
        }
        return NativeOffloadResult(0, OffloadOutput.formatBody(body, args))
    }

    private fun list(args: OffloadArgs): NativeOffloadResult {
        val sessions = AuditRecorder.sessions()
        val body = if (sessions.isEmpty()) {
            "No audit logs yet."
        } else {
            buildString {
                append("Sessions with audit logs:\n")
                for ((id, count) in sessions) append("$id · $count entries\n")
            }
        }
        return NativeOffloadResult(0, OffloadOutput.formatBody(body, args) + "\n")
    }

    companion object {
        private const val HELP_TEXT = """minis-audit — per-session audit log of agent tool executions.

Usage:
  minis-audit show [--session <id>] [--limit N] [--tool <name>]
      Show audit entries (default: the calling session, newest 50,
      oldest first). One line per tool call: time, tool, OK/FAIL,
      duration, and a digest of what it did (command / path / url).
  minis-audit list
      List sessions that have an audit log, with entry counts.

The log is written host-side per session and is read-only from the
sandbox: it cannot be edited or cleared from here."""
    }
}
