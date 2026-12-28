package com.openminis.app.agent

import com.openminis.app.logging.AppLogger
import org.json.JSONObject
import java.io.File

/**
 * [fix41] Per-session audit log of agent tool executions.
 *
 * The chat transcript shows tool calls, but it is not an audit trail: it
 * interleaves full outputs, gets pruned/compacted, and cannot be scanned
 * or queried after the fact. This recorder appends ONE compact JSON line
 * per executed tool call to a host-side file:
 *
 *   filesDir/minis-sessions/<sessionId>/audit.jsonl
 *
 * The file deliberately does NOT live under a guest-mounted subdir
 * (workspace/attachments/…), so the sandbox cannot rewrite its own
 * history; the read path is the host-side `minis-audit` offload CLI.
 * Recording must never break a tool call: every failure is swallowed.
 *
 * Line shape: {"ts":…,"tool":"shell_execute","title":"…","digest":"…",
 *              "ok":true,"ms":812}
 */
object AuditRecorder {
    private const val TAG = "Audit"
    private const val FILE_NAME = "audit.jsonl"
    private const val ROTATED_NAME = "audit.jsonl.1"
    private const val MAX_FILE_BYTES = 2_000_000L
    private const val DIGEST_MAX = 300

    @Volatile
    private var sessionsDir: File? = null
    private val lock = Any()

    fun install(filesDir: File) {
        sessionsDir = File(filesDir, "minis-sessions")
    }

    private fun auditFile(sessionId: String): File? {
        val base = sessionsDir ?: return null
        if (sessionId.isBlank() || sessionId.contains('/') || sessionId.contains('\\')) return null
        return File(File(base, sessionId), FILE_NAME)
    }

    /** Record one finished tool execution. Called from ChatViewModel's dispatch funnel. */
    fun record(
        sessionId: String,
        tool: String,
        title: String,
        argsJson: String,
        success: Boolean,
        durationMs: Long,
    ) {
        val digest = digest(tool, argsJson)
        AppLogger.info(
            TAG,
            "[$sessionId] $tool ${if (success) "OK" else "FAIL"} ${durationMs}ms $digest",
        )
        val file = auditFile(sessionId) ?: return
        val line = JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("tool", tool)
            .put("title", title)
            .put("digest", digest)
            .put("ok", success)
            .put("ms", durationMs)
            .toString()
        synchronized(lock) {
            runCatching {
                file.parentFile?.mkdirs()
                if (file.exists() && file.length() > MAX_FILE_BYTES) {
                    val rotated = File(file.parentFile, ROTATED_NAME)
                    if (rotated.exists()) rotated.delete()
                    file.renameTo(rotated)
                }
                file.appendText(line + "\n", Charsets.UTF_8)
            }
        }
    }

    /**
     * The one-line summary of WHAT a call did, per tool: the command for
     * shell_execute, the path for file tools, action+url for browser_use.
     * Never the full args (they can carry file contents and secrets).
     */
    fun digest(tool: String, argsJson: String): String {
        val args = runCatching { JSONObject(argsJson) }.getOrNull() ?: return ""
        val raw = when (tool) {
            "shell_execute" -> {
                val action = args.optString("action", "run")
                val cmd = args.optString("command", "")
                val job = args.optString("job_id", "")
                buildString {
                    if (action != "run") append("action=").append(action).append(' ')
                    if (job.isNotBlank()) append("job=").append(job).append(' ')
                    append(cmd)
                }
            }
            "file_read", "file_write", "file_edit", "read_image" ->
                args.optString("path", "").ifBlank { args.optString("file_path", "") }
            "browser_use" -> {
                val action = args.optString("action", "")
                val url = args.optString("url", "")
                listOf(action, url).filter { it.isNotBlank() }.joinToString(" ")
            }
            // [visual-agent] Task text can carry dictated secrets; length only.
            // Per-step lines (tool=visual_agent from the runner) carry
            // step/action/summary instead and pass through that shape.
            "visual_agent" -> {
                val task = args.optString("task", "")
                if (task.isNotEmpty()) "task(${task.length} chars) max_steps=${args.optInt("max_steps", 30)}"
                else listOf(
                    args.optInt("step", 0).takeIf { it > 0 }?.let { "step=$it" },
                    args.optString("summary", "").ifBlank { args.optString("note", "") },
                ).filterNotNull().filter { it.isNotBlank() }.joinToString(" ")
            }
            "memory_write", "memory_get" ->
                args.optString("key", "").ifBlank { args.optString("name", "") }
            else -> {
                // Generic: the args minus tool_title, flattened and capped.
                val copy = JSONObject(argsJson)
                copy.remove("tool_title")
                copy.toString()
            }
        }
        return raw.replace('\n', ' ').take(DIGEST_MAX)
    }

    /** Parsed audit lines for [sessionId], oldest first (rotated file included). */
    fun read(sessionId: String): List<JSONObject> {
        val file = auditFile(sessionId) ?: return emptyList()
        val out = ArrayList<JSONObject>()
        synchronized(lock) {
            for (f in listOf(File(file.parentFile, ROTATED_NAME), file)) {
                if (!f.exists()) continue
                runCatching {
                    f.forEachLine(Charsets.UTF_8) { line ->
                        if (line.isNotBlank()) {
                            runCatching { JSONObject(line) }.getOrNull()?.let { out.add(it) }
                        }
                    }
                }
            }
        }
        return out
    }

    /** Sessions that have an audit file, with entry counts. */
    fun sessions(): List<Pair<String, Int>> {
        val base = sessionsDir ?: return emptyList()
        val dirs = base.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val count = read(dir.name).size
            if (count > 0) dir.name to count else null
        }.sortedBy { it.first }
    }
}
