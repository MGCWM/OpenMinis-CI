package com.openminis.app.agent.visual

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.agent.AuditRecorder
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.logging.AppLogger
import com.openminis.app.provider.LLMProvider
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.offload.OffloadGate
import com.openminis.app.tools.ToolExecutionResult
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * [visual-agent] The screenshot -> model -> action loop behind the
 * `visual_agent` tool (AutoGLM-style phone control).
 *
 * The model is the session's own (built by ChatViewModel from the active
 * entry, same provider config as the chat — nothing new to configure) and
 * must have native image input; ChatViewModel refuses text-only models
 * before this runs. Actions execute through [MinisAccessibilityService]
 * directly (the internal API under `android-a11y-cli`), under the same
 * `a11y_cli` permission gate the CLI passes, so the user's Integrations
 * setting governs both surfaces.
 *
 * Safety gates: step cap (default 30, max 100), stop after 3 consecutive
 * unchanged screens, one retry on unparseable model output then stop,
 * per-step audit lines, and coroutine cancellation (the chat Stop button)
 * propagates out of every wait and model call.
 */
object VisualAgentRunner {
    private const val TAG = "VisualAgent"
    private const val MODEL_TIMEOUT_MS = 90_000L
    private const val SETTLE_MS = 600L
    private const val SCREENSHOT_SCALE = 0.5f
    private const val MAX_UI_NODES = 120

    private val SYSTEM_PROMPT = """
        You are a phone-control agent. Each step you receive a screenshot of the
        current screen plus a list of visible UI elements with centers in
        0-1000 coordinates (x right, y down; 0,0 is top-left, 1000,1000 is
        bottom-right). Decide the single next action toward the task.

        Reply with exactly one JSON object, no prose, no code fence:
        {"type":"tap","x":500,"y":300}
        {"type":"swipe","x":500,"y":800,"x2":500,"y2":200}
        {"type":"input","text":"text to type"}   (replaces the focused field's content; tap the field first)
        {"type":"back"}  {"type":"home"}  {"type":"wait","ms":1000}
        {"type":"done","reason":"what was accomplished"}
        {"type":"fail","reason":"why the task cannot be completed"}

        Rules: one action per reply. Prefer tapping an element center from the
        UI list when one matches. If the Minis app itself is in the foreground
        and the task needs another app, press home first. Use done only when
        the screenshot proves the task is complete. If you are stuck or the
        task is impossible from here, use fail instead of repeating actions.
    """.trimIndent()

    suspend fun run(
        sessionId: String,
        task: String,
        maxSteps: Int,
        provider: LLMProvider,
    ): ToolExecutionResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ToolExecutionResult(
                "visual_agent needs Android 11+ (accessibility screenshot API); this device is API ${Build.VERSION.SDK_INT}.",
                false,
            )
        }
        // Same gate as android-a11y-cli: the user's Integrations permission
        // for a11y_cli governs automated tapping however it is reached.
        val decision = OffloadGate.decide(
            "a11y_cli", "android-a11y-cli",
            NativeOffloadRequest(
                pid = 0,
                argv = listOf("android-a11y-cli", "visual"),
                env = emptyMap(),
                cwd = "",
                sessionId = sessionId,
            ),
        )
        if (!decision.allowed) {
            return ToolExecutionResult(
                "visual_agent is blocked by the accessibility permission setting " +
                    "(reason=${decision.reason?.wire}). Open Settings → Permissions → " +
                    "Integrations to allow android-a11y-cli, then retry.",
                false,
            )
        }
        val svc = MinisAccessibilityService.getInstance() ?: return ToolExecutionResult(
            "visual_agent needs the Minis accessibility service, which is not running. " +
                "Enable Minis under Settings → Accessibility, then retry.",
            false,
        )

        val history = mutableListOf<String>()
        val tracker = NoChangeTracker(limit = 3)
        var lastNote: String? = null

        for (step in 1..maxSteps) {
            currentCoroutineContext().ensureActive()
            val stepStart = System.currentTimeMillis()

            // [fix50] takeScreenshot times out transiently (5s latch,
            // seen on device 2026-12-28 right after home/tap); retry
            // with backoff instead of silently stopping the run.
            var shot = svc.captureScreenshot(Display.DEFAULT_DISPLAY)
            var shotAttempt = 1
            while (shot.bitmap == null && shotAttempt < 3) {
                AppLogger.info(
                    TAG,
                    "step $step screenshot attempt $shotAttempt failed " +
                        "(${shot.errorCode}: ${shot.errorMessage}); retrying",
                )
                kotlinx.coroutines.delay(800L * shotAttempt)
                currentCoroutineContext().ensureActive()
                shot = svc.captureScreenshot(Display.DEFAULT_DISPLAY)
                shotAttempt++
            }
            val bitmap = shot.bitmap ?: run {
                audit(
                    sessionId, step,
                    "screenshot failed after $shotAttempt attempts " +
                        "(${shot.errorCode ?: "unknown"}: ${shot.errorMessage ?: ""})",
                    false, stepStart,
                )
                return stopped(
                    history, step - 1,
                    "screenshot failed after $shotAttempt attempts " +
                        "(${shot.errorCode ?: "unknown"}: ${shot.errorMessage ?: ""})",
                )
            }
            val screenW = bitmap.width
            val screenH = bitmap.height
            val png = encodePng(bitmap)
            if (tracker.onScreen(VisualActionLogic.screenHash(png))) {
                return stopped(
                    history, step - 1,
                    "screen unchanged for 3 consecutive steps; stopping instead of repeating actions",
                )
            }

            val prompt = VisualActionLogic.buildStepPrompt(
                task = task,
                step = step,
                maxSteps = maxSteps,
                foregroundPackage = svc.foregroundPackage().first,
                history = history,
                uiDump = uiDump(svc, screenW, screenH),
                retryNote = lastNote,
            )
            lastNote = null

            var action = try {
                askModel(provider, prompt, png)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // user Stop: unwind, never a step outcome
            } catch (e: Exception) {
                // Model/provider failure (incl. the per-call timeout,
                // already converted in askModel): stop with the history
                // instead of failing the whole turn.
                audit(sessionId, step, "model call failed: ${e.message}", false, stepStart)
                return stopped(history, step - 1, "model call failed: ${e.message ?: e.javaClass.simpleName}")
            }
            if (action == null) {
                // One retry with the correction spelled out, then stop.
                action = try {
                    askModel(
                        provider,
                        prompt + "\nYour previous reply was not a valid action JSON object. " +
                            "Reply with exactly one JSON object like {\"type\":\"tap\",\"x\":500,\"y\":300}.",
                        png,
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    audit(sessionId, step, "model call failed: ${e.message}", false, stepStart)
                    return stopped(history, step - 1, "model call failed: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            if (action == null) {
                audit(sessionId, step, "unparseable model output", false, stepStart)
                return stopped(history, step - 1, "model did not return a valid action JSON after one retry")
            }

            when (action.type) {
                "done" -> {
                    audit(sessionId, step, action, true, stepStart)
                    return ToolExecutionResult(
                        "visual_agent done in $step step(s): ${action.reason.orEmpty()}\n" +
                            historyText(history),
                        true,
                    )
                }
                "fail" -> {
                    audit(sessionId, step, action, false, stepStart)
                    return stopped(history, step, "model gave up: ${action.reason.orEmpty()}")
                }
            }

            val outcome = execute(svc, action, screenW, screenH)
            audit(sessionId, step, action, outcome == null, stepStart)
            history += "step $step: ${action.summary()}" +
                (outcome?.let { " -> $it" } ?: "")
            if (outcome != null) {
                // Fed back next step so the model can route around it
                // (e.g. input with no focused field -> tap the field first).
                lastNote = "Note: the previous action did not take effect: $outcome"
            }
            AppLogger.info(TAG, "step $step/${maxSteps} ${action.summary()}${outcome?.let { " ($it)" } ?: ""}")
            delay(SETTLE_MS)
        }
        return stopped(history, maxSteps, "reached the $maxSteps-step limit without finishing")
    }

    /** One model call; null when the reply carries no usable action. */
    private suspend fun askModel(provider: LLMProvider, prompt: String, png: ByteArray): VisualAction? {
        val response = try {
            withTimeout(MODEL_TIMEOUT_MS) {
                provider.sendMessage(
                    messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = prompt)),
                    systemPrompt = SYSTEM_PROMPT,
                    maxTokens = 1024,
                    temperature = 0.0,
                    imageParts = listOf(LLMMessage.ImagePart(data = png, mimeType = "image/png")),
                )
            }
        } catch (e: TimeoutCancellationException) {
            throw IllegalStateException("visual_agent model call timed out after ${MODEL_TIMEOUT_MS / 1000}s")
        }
        // CancellationException (user Stop) is deliberately not caught:
        // it must unwind the loop, not become a step outcome.
        return VisualActionLogic.parseAction(response.text)
    }

    /** Execute one action; null on success, else why it did not take effect. */
    private suspend fun execute(
        svc: MinisAccessibilityService,
        action: VisualAction,
        screenW: Int,
        screenH: Int,
    ): String? = when (action.type) {
        "tap" -> {
            val x = VisualActionLogic.denormalize(action.x ?: 0, screenW)
            val y = VisualActionLogic.denormalize(action.y ?: 0, screenH)
            val path = Path().apply {
                moveTo(x.toFloat(), y.toFloat())
                lineTo(x.toFloat() + 0.1f, y.toFloat() + 0.1f)
            }
            if (svc.dispatchSimpleGesture(path, 0L, 50L)) null else "tap gesture cancelled"
        }
        "swipe" -> {
            val path = Path().apply {
                moveTo(
                    VisualActionLogic.denormalize(action.x ?: 0, screenW).toFloat(),
                    VisualActionLogic.denormalize(action.y ?: 0, screenH).toFloat(),
                )
                lineTo(
                    VisualActionLogic.denormalize(action.x2 ?: 0, screenW).toFloat(),
                    VisualActionLogic.denormalize(action.y2 ?: 0, screenH).toFloat(),
                )
            }
            if (svc.dispatchSimpleGesture(path, 0L, 300L)) null else "swipe gesture cancelled"
        }
        "input" -> {
            val focused = svc.rootNodes()
                .firstNotNullOfOrNull { it.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
            when {
                focused == null -> "no editable field is focused; tap the field first"
                svc.setNodeText(focused, action.text.orEmpty()) -> null
                else -> "ACTION_SET_TEXT rejected (field may not be editable)"
            }
        }
        "back" ->
            if (svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) null
            else "global BACK rejected"
        "home" ->
            if (svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) null
            else "global HOME rejected"
        "wait" -> {
            delay(action.ms ?: VisualActionLogic.DEFAULT_WAIT_MS)
            null
        }
        else -> "unsupported action ${action.type}"
    }

    /** Compact visible-element list with normalized centers, capped. */
    private fun uiDump(svc: MinisAccessibilityService, screenW: Int, screenH: Int): String {
        val lines = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 12 || lines.size >= MAX_UI_NODES) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = text.ifEmpty { desc }
            if (label.isNotEmpty() && node.isVisibleToUser) {
                val r = Rect()
                node.getBoundsInScreen(r)
                val cx = VisualActionLogic.normalize(r.centerX(), screenW)
                val cy = VisualActionLogic.normalize(r.centerY(), screenH)
                val flags = buildList {
                    if (node.isClickable) add("clickable")
                    if (node.isEditable) add("editable")
                    if (node.isScrollable) add("scrollable")
                    if (node.isFocused) add("focused")
                }.joinToString(",")
                lines += "\"${label.take(80)}\" center=($cx,$cy)" +
                    if (flags.isEmpty()) "" else " $flags"
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        svc.rootNodes().forEach { walk(it, 0) }
        return lines.joinToString("\n")
    }

    /** Downscale + PNG-encode; recycles [bitmap] and any scaled copy. */
    private fun encodePng(bitmap: Bitmap): ByteArray {
        val scaled = if (SCREENSHOT_SCALE == 1.0f) bitmap else Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * SCREENSHOT_SCALE).toInt().coerceAtLeast(1),
            (bitmap.height * SCREENSHOT_SCALE).toInt().coerceAtLeast(1),
            true,
        )
        try {
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.PNG, 100, baos)
            return baos.toByteArray()
        } finally {
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
        }
    }

    /**
     * Terminal non-done outcome. success=true on purpose: the actions
     * already happened on the phone, and an errored tool result invites
     * the model to retry the whole task and repeat them. The text says
     * plainly that it stopped and why. (Precondition refusals above —
     * nothing ran — stay success=false.)
     */
    private fun stopped(history: List<String>, stepsDone: Int, why: String): ToolExecutionResult =
        ToolExecutionResult(
            "visual_agent stopped after $stepsDone step(s): $why\n" + historyText(history) +
                "\nDo NOT call visual_agent again for this task — the actions above already " +
                "happened on the phone and repeating them loops. Report this outcome to the user.",
            true,
        )

    private fun historyText(history: List<String>): String =
        if (history.isEmpty()) "No actions were taken."
        else "Actions taken:\n" + history.joinToString("\n") { "- $it" }

    /** Per-step audit line; typed text never enters the log (length only). */
    private fun audit(
        sessionId: String,
        step: Int,
        action: VisualAction,
        success: Boolean,
        startMs: Long,
    ) {
        val args = JSONObject()
            .put("step", step)
            .put("action", action.type)
            .put("summary", action.summary())
        AuditRecorder.record(
            sessionId = sessionId,
            tool = "visual_agent",
            title = "visual step $step",
            argsJson = args.toString(),
            success = success,
            durationMs = System.currentTimeMillis() - startMs,
        )
    }

    private fun audit(sessionId: String, step: Int, note: String, success: Boolean, startMs: Long) {
        val args = JSONObject().put("step", step).put("note", note)
        AuditRecorder.record(
            sessionId = sessionId,
            tool = "visual_agent",
            title = "visual step $step",
            argsJson = args.toString(),
            success = success,
            durationMs = System.currentTimeMillis() - startMs,
        )
    }
}
