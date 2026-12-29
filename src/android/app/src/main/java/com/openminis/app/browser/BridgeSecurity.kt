package com.openminis.app.browser

import java.io.File

/**
 * Pure guards for the `__minis__` JS bridge (security audit 2026-12-29).
 * No Android dependencies so scripts/collab/probes/p52 can replicate this
 * logic verbatim on the JVM.
 */
object BridgeSecurity {

    /** Decoded blob-download ceiling. The payload already crossed the
     *  bridge as an in-memory data-URL string; anything larger belongs on
     *  the streaming http download path, not in a ByteArray. */
    const val MAX_BLOB_BYTES: Int = 32 * 1024 * 1024

    /**
     * Reduce a page-supplied filename to a plain basename: path separators
     * (both kinds), control characters and leading/trailing dots or spaces
     * are stripped, length is capped keeping a short extension. Never
     * returns empty, "." or "..".
     */
    fun sanitizeDownloadFilename(raw: String?): String {
        var name = raw.orEmpty().replace('\\', '/').substringAfterLast('/')
        name = name.filter { it.code >= 0x20 && it.code != 0x7F }
        name = name.trim().trim('.', ' ')
        if (name.isEmpty()) return "download"
        if (name.length > 180) {
            val ext = name.substringAfterLast('.', "")
            name = if (ext.isNotEmpty() && ext.length <= 16) {
                name.substringBeforeLast('.').take(180 - ext.length - 1) + "." + ext
            } else {
                name.take(180)
            }
            name = name.trim().trim('.', ' ')
            if (name.isEmpty()) return "download"
        }
        return name
    }

    /** True when [file]'s canonical path sits directly inside [dir]. */
    fun isDirectChild(dir: File, file: File): Boolean =
        file.canonicalFile.parentFile == dir.canonicalFile

    /**
     * Upper bound on decoded bytes for a data-URL payload, computed from
     * its length alone so oversize payloads are rejected before decoding.
     * Base64 expands 3 bytes to 4 chars; percent-decoding never grows.
     */
    fun estimatedDecodedBytes(payloadLength: Int, base64: Boolean): Long =
        if (base64) payloadLength.toLong() * 3 / 4 + 3 else payloadLength.toLong()

    fun exceedsBlobLimit(payloadLength: Int, base64: Boolean): Boolean =
        estimatedDecodedBytes(payloadLength, base64) > MAX_BLOB_BYTES
}
