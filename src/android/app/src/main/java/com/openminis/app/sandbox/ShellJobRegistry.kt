package com.openminis.app.sandbox

import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * [fix40] Background shell jobs — the engine behind
 * `shell_execute(background=true)`.
 *
 * A foreground shell_execute blocks the agent's turn until the command
 * exits (up to an hour). A background job instead runs the SAME prepared
 * command under its own synthetic session id (`shelljob-<id>`, with the
 * owner's fsSessionId, so the job sees the owner's /var/minis workspace
 * and its own stop epoch / shell pool — cancelling a job can never kill
 * the conversation's shells, and the conversation's Stop button never
 * kills a job). The tool call returns at once with the job id; when the
 * command finishes, the result is delivered into the owner's chat as a
 * programmatic prompt via [completionDispatcher] (installed by MinisApp,
 * the same HeadlessChatRunner path AgentJobRegistry's follow-ups use).
 *
 * Jobs are in-memory only: an app restart kills the shells anyway, so a
 * persisted job could never be resumed — its id simply stops resolving.
 */
object ShellJobRegistry {
    private const val TAG = "ShellJobRegistry"
    const val MAX_RUNNING_PER_OWNER = 4
    /** Finished jobs retained PER OWNER (was one global pool of 20). */
    const val MAX_RETAINED_FINISHED = 20
    /**
     * [audit-2026-12-29] Extra finished jobs an owner may retain while
     * their result is still unconsumed (the completion card only carries
     * a preview; "fetch the rest" needs the job alive). Past this hard
     * bound the oldest unconsumed go too, so retention stays bounded.
     */
    const val MAX_RETAINED_UNCONSUMED_EXTRA = 20
    private const val CALLBACK_PREVIEW_CHARS = 3000

    /** [fix47] Grace before the completion card goes out; see [deliverCompletion]. */
    private const val COMPLETION_GRACE_MS = 15_000L

    enum class State { RUNNING, DONE, CANCELLED, FAILED }

    class ShellJob(
        val id: String,
        val ownerSessionId: String,
        val title: String,
        val command: String,
        val startedAtMs: Long,
    ) {
        @Volatile var state: State = State.RUNNING
        @Volatile var exitCode: Int? = null
        @Volatile var finishedAtMs: Long? = null
        @Volatile var output: String? = null
        @Volatile var cancelRequested: Boolean = false

        /**
         * [fix47] The agent already fetched this finished job's outcome
         * in-turn (action=result, or action=status on the finished job),
         * so the completion card would only wake a redundant turn that
         * answers "already handled" (cai's screenshot, 2026-12-27).
         */
        @Volatile var resultConsumed: Boolean = false

        /** ExecutionCoordinator session key: this job's private shell pool. */
        val jobSessionId: String get() = "shelljob-$id"

        val elapsedMs: Long
            get() = (finishedAtMs ?: System.currentTimeMillis()) - startedAtMs
    }

    /** Installed by MinisApp; delivers the completion message into the owner's chat. */
    @Volatile
    var completionDispatcher: ((sessionId: String, text: String) -> Unit)? = null

    private val jobs = ConcurrentHashMap<String, ShellJob>()
    /** [audit-2026-12-29] Admission lock: cap check + insert are one step. */
    private val startLock = Any()
    private val seq = AtomicInteger(0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Start [command] in the background. Returns null when the owner
     * already has [MAX_RUNNING_PER_OWNER] jobs running.
     */
    fun start(
        ownerSessionId: String,
        fsSessionId: String?,
        title: String,
        command: String,
        timeoutMs: Long,
    ): ShellJob? {
        // Count and insert under one lock: concurrent starts (parallel
        // tool calls) each saw "3 running" and all inserted, blowing
        // past MAX_RUNNING_PER_OWNER.
        val job = synchronized(startLock) {
            val running = jobs.values.count { it.ownerSessionId == ownerSessionId && it.state == State.RUNNING }
            if (running >= MAX_RUNNING_PER_OWNER) return null
            val id = "sj-" + System.currentTimeMillis().toString(36) + "-" + seq.incrementAndGet()
            ShellJob(id, ownerSessionId, title, command, System.currentTimeMillis())
                .also { jobs[it.id] = it }
        }
        AppLogger.info(TAG, "job ${job.id} started owner=${ownerSessionId.take(8)} title=$title")
        scope.launch {
            try {
                val result = ExecutionCoordinator.execute(
                    sessionId = job.jobSessionId,
                    command = command,
                    timeout = timeoutMs,
                    fsSessionId = fsSessionId,
                )
                job.exitCode = result.exitCode
                job.output = result.output
                job.state = when {
                    job.cancelRequested -> State.CANCELLED
                    result.exitCode == 0 -> State.DONE
                    else -> State.FAILED
                }
            } catch (t: Throwable) {
                job.state = if (job.cancelRequested) State.CANCELLED else State.FAILED
                job.output = "Error: ${t.message}"
                AppLogger.warning(TAG, "job ${job.id} threw: ${t.message}")
            } finally {
                job.finishedAtMs = System.currentTimeMillis()
                // Free the job's private shell pool; nothing may reuse the id.
                runCatching { ExecutionCoordinator.sessionDidTerminate(job.jobSessionId) }
                pruneFinished(job.ownerSessionId)
                deliverCompletion(job)
            }
        }
        return job
    }

    fun job(id: String): ShellJob? = jobs[id]

    fun jobsFor(ownerSessionId: String): List<ShellJob> =
        jobs.values.filter { it.ownerSessionId == ownerSessionId }.sortedByDescending { it.startedAtMs }

    /** Kill the job's own shells; the run loop settles the final state. */
    fun cancel(id: String): ShellJob? {
        val job = jobs[id] ?: return null
        if (job.state != State.RUNNING) return job
        job.cancelRequested = true
        AppLogger.info(TAG, "job ${job.id} cancel requested")
        ExecutionCoordinator.stopCurrentCommand(job.jobSessionId)
        return job
    }

    /** One-line status for action=status listings. */
    fun describe(job: ShellJob): String {
        val cmd = job.command.replace('\n', ' ').take(80)
        val exit = if (job.state == State.RUNNING) "" else " exit=${job.exitCode ?: "?"}"
        return "${job.id} · ${job.state}$exit · ${formatElapsed(job.elapsedMs)} · \"${job.title}\" · $cmd"
    }

    fun formatElapsed(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s < 60) "${s}s" else "${s / 60}m${(s % 60).toString().padStart(2, '0')}s"
    }

    /**
     * [audit-2026-12-29] Prune only [ownerSessionId]'s finished jobs: the
     * old global pool let one busy session evict another session's
     * results before they were fetched. The newest
     * [MAX_RETAINED_FINISHED] always stay; beyond that, consumed results
     * go first and unconsumed ones are kept up to
     * [MAX_RETAINED_UNCONSUMED_EXTRA] more (oldest dropped past that).
     */
    private fun pruneFinished(ownerSessionId: String) {
        val finished = jobs.values
            .filter { it.ownerSessionId == ownerSessionId && it.state != State.RUNNING }
            .sortedByDescending { it.finishedAtMs ?: 0L }
        if (finished.size <= MAX_RETAINED_FINISHED) return
        val excess = finished.drop(MAX_RETAINED_FINISHED)
        val keepUnconsumed = excess.filter { !it.resultConsumed }
            .take(MAX_RETAINED_UNCONSUMED_EXTRA)
            .mapTo(HashSet()) { it.id }
        excess.filter { it.id !in keepUnconsumed }.forEach { jobs.remove(it.id) }
    }

    private fun deliverCompletion(job: ShellJob) {
        // [fix47] Hold the card briefly: an agent polling in-turn usually
        // fetches the result within seconds of the job finishing, and a
        // card queued behind that turn only buys a redundant wake-up.
        // Unfetched jobs still get their card after the grace.
        scope.launch {
            kotlinx.coroutines.delay(COMPLETION_GRACE_MS)
            if (job.resultConsumed) {
                AppLogger.info(TAG, "job ${job.id} completion card skipped — result already fetched")
                return@launch
            }
            deliverCompletionNow(job)
        }
    }

    private fun deliverCompletionNow(job: ShellJob) {
        val dispatcher = completionDispatcher
        if (dispatcher == null) {
            AppLogger.warning(TAG, "job ${job.id} finished (${job.state}) — no completion dispatcher installed")
            return
        }
        val full = job.output.orEmpty()
        val preview = if (full.length <= CALLBACK_PREVIEW_CHARS) {
            full
        } else {
            full.take(CALLBACK_PREVIEW_CHARS) +
                "\n… [preview cut at $CALLBACK_PREVIEW_CHARS of ${full.length} chars — " +
                "fetch the rest with shell_execute action=result job_id=${job.id}]"
        }
        val text = buildString {
            append(
                when (job.state) {
                    State.DONE -> "[Background shell job finished]"
                    State.CANCELLED -> "[Background shell job cancelled]"
                    else -> "[Background shell job failed]"
                },
            )
            append("\njob_id: ${job.id}")
            append("\ntitle: ${job.title}")
            append("\ncommand: ${job.command.take(200)}")
            append("\nexit code: ${job.exitCode ?: "?"} · elapsed: ${formatElapsed(job.elapsedMs)}")
            append("\noutput:\n")
            append(preview.ifBlank { "(no output)" })
        }
        runCatching { dispatcher(job.ownerSessionId, text) }
            .onFailure { AppLogger.warning(TAG, "job ${job.id} completion delivery failed: ${it.message}") }
    }
}
