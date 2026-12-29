package com.openminis.app.provider

import com.openminis.app.data.model.LLMError
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Parse a streamed tool call's accumulated argument text.
 *
 * Blank means a genuinely argument-less call and yields `{}`. Anything
 * non-blank must be exactly one complete JSON object: truncated or
 * unparseable arguments fail the stream as [LLMError.TransientError]
 * instead of being handed over as `{}` and executed with empty/default
 * parameters (the Anthropic closeUnterminatedTool principle, applied to
 * every provider path that finalizes a tool call).
 */
internal fun parseToolCallArgs(raw: String, toolName: String): JSONObject {
    if (raw.isBlank()) return JSONObject()
    val tokener = JSONTokener(raw)
    val value = try {
        tokener.nextValue()
    } catch (_: Exception) {
        null
    }
    if (value !is JSONObject || tokener.nextClean() != 0.toChar()) {
        throw LLMError.TransientError(
            "The response ended in the middle of a tool call ($toolName): " +
                "its arguments were truncated or unparseable (${raw.length} chars) and were not run.",
        )
    }
    return value
}
