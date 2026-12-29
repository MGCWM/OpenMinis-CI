package com.openminis.app.sandbox.offload

import com.openminis.app.offload.OffloadPermissionManager
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * Tri-state agent gate for `android-*` offload CLIs. Sits at the
 * NativeOffloadHandler entry point so every shell invocation of a CLI —
 * regardless of how the LLM constructed the command — passes through
 * the same BYPASS / ASK_ONCE / NOT_ALLOWED policy stored in
 * [OffloadPermissionManager].
 *
 * Why a helper:
 *   * `NativeOffloadHandler.handle` is synchronous (the offload IPC
 *     server invokes it from a worker thread and writes the result
 *     into the guest's tmp file before replying). [checkPermission]
 *     is suspend (ASK_ONCE awaits user input on a coroutine), so we
 *     bridge with `runBlocking`. The block is fine on this thread —
 *     the IPC reply already gates further guest progress on its
 *     return.
 *   * Every handler shares the same prompt-and-cache flow, so the
 *     boilerplate lives here rather than 5+ copy-pastes.
 *
 * Session scope: T340 — the chat session id forwarded by the agent
 * shell via the `MINIS_CHAT_SESSION_ID` env var, but only the
 * token-verified form ([NativeOffloadRequest.gateSessionId]): the raw
 * env var is guest-writable, so trusting it let a command dodge a
 * session denial with a random id or borrow another session's grant.
 * Falls back to `OFFLOAD_GLOBAL_SESSION_ID` when the offload runs
 * outside a chat (e.g. interactive terminal) or the pair does not
 * verify. This keeps "Allow in this session" grants from leaking
 * across chat sessions.
 */
internal object OffloadGate {
    /**
     * @return true if the CLI may proceed; false → handler should
     * short-circuit with a PERMISSION_DENIED envelope pointing the
     * user to Settings → Permissions.
     */
    fun allow(toolName: String, displayName: String, sessionId: String? = null): Boolean = runBlocking {
        OffloadPermissionManager.checkPermission(
            toolName,
            displayName,
            sessionId ?: OffloadPermissionManager.OFFLOAD_GLOBAL_SESSION_ID,
        )
    }

    /** Overload that pulls the chat session id straight off the request. */
    fun allow(toolName: String, displayName: String, request: NativeOffloadRequest): Boolean =
        allow(toolName, displayName, request.gateSessionId)

    /**
     * [FEAT-261111-01] [allow] with the reason, for handlers that put it in
     * their PERMISSION_DENIED reply (`error.reason`). Same session rule.
     */
    fun decide(
        toolName: String,
        displayName: String,
        request: NativeOffloadRequest,
    ): OffloadPermissionManager.Decision = runBlocking {
        OffloadPermissionManager.checkPermissionDetailed(
            toolName,
            displayName,
            request.gateSessionId ?: OffloadPermissionManager.OFFLOAD_GLOBAL_SESSION_ID,
        )
    }

    /**
     * Convenience: gate the call and return null when allowed, or a
     * pre-formatted PERMISSION_DENIED envelope when not. Lets a handler
     * write `enforce(...)?.let { return it }` at the top of `handle`.
     */
    fun enforce(
        toolName: String,
        displayName: String,
        args: OffloadArgs,
        request: NativeOffloadRequest? = null,
    ): NativeOffloadResult? {
        if (allow(toolName, displayName, request?.gateSessionId)) return null
        val body = JSONObject()
            .put("error", "permission_denied")
            .put("message",
                "Agent is not allowed to use $displayName. Open Settings → Permissions to change.")
            .toString()
        return NativeOffloadResult(126, OffloadOutput.formatBody(body, args) + "\n")
    }
}
