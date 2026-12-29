// p52 — 安全审计第一批（深链命令 / blob bridge / async JS token）离析探针
// BridgeSecurity 与 DeepLinkHandler.sanitizeInitCommand 逐字复刻；
// token 映射复刻 BrowserUseManager 的 register/complete/unregister 语义。
import java.io.File
import java.nio.file.Files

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

fun sanitizeInitCommand(raw: String?): String? =
    raw?.filter { it == '\t' || (it.code >= 0x20 && it.code != 0x7F) }

// Token map semantics (deferred replaced by a completion recorder).
class TokenMap {
    private val lock = Any()
    private val pending = mutableMapOf<String, String>()
    fun register(id: String): String {
        val token = java.util.UUID.randomUUID().toString()
        synchronized(lock) { pending[token] = id }
        return token
    }
    fun unregister(token: String) { synchronized(lock) { pending.remove(token) } }
    fun complete(token: String): String? = synchronized(lock) { pending.remove(token) }
}

var failures = 0
fun check(name: String, cond: Boolean) {
    if (!cond) { failures++; println("FAIL: $name") }
}
fun checkEq(name: String, got: Any?, want: Any?) {
    if (got != want) { failures++; println("FAIL: $name got=$got want=$want") }
}

fun main() {
    // 1) 深链 init_command 剥控制字符
    checkEq("newline stripped", sanitizeInitCommand("id\n"), "id")
    checkEq("crlf stripped", sanitizeInitCommand("id\r\nwhoami"), "idwhoami")
    checkEq("ctrl-c stripped", sanitizeInitCommand("\u0003id"), "id")
    checkEq("esc stripped", sanitizeInitCommand("\u001B[31mid"), "[31mid")
    checkEq("tab kept", sanitizeInitCommand("echo\thi"), "echo\thi")
    checkEq("plain kept", sanitizeInitCommand("ssh user@host"), "ssh user@host")
    checkEq("null stays null", sanitizeInitCommand(null), null)
    checkEq("unicode kept", sanitizeInitCommand("echo 设置"), "echo 设置")

    // 2) 文件名清洗
    val S = BridgeSecurity
    checkEq("traversal", S.sanitizeDownloadFilename("../../x.txt"), "x.txt")
    checkEq("backslash traversal", S.sanitizeDownloadFilename("..\\..\\x.txt"), "x.txt")
    checkEq("absolute", S.sanitizeDownloadFilename("/etc/passwd"), "passwd")
    checkEq("dotdot only", S.sanitizeDownloadFilename(".."), "download")
    checkEq("empty", S.sanitizeDownloadFilename(""), "download")
    checkEq("null name", S.sanitizeDownloadFilename(null), "download")
    checkEq("hidden file dots trimmed", S.sanitizeDownloadFilename(".bashrc"), "bashrc")
    checkEq("control stripped", S.sanitizeDownloadFilename("a\u0000b\nc.txt"), "abc.txt")
    checkEq("normal kept", S.sanitizeDownloadFilename("report 2026.pdf"), "report 2026.pdf")
    checkEq("trailing dot/space", S.sanitizeDownloadFilename("file.txt. "), "file.txt")
    val long = S.sanitizeDownloadFilename("a".repeat(300) + ".pdf")
    check("long capped with ext", long.length <= 180 && long.endsWith(".pdf"))

    // canonical 直接子校验
    val dir = Files.createTempDirectory("p52").toFile()
    check("direct child ok", S.isDirectChild(dir, File(dir, "x.txt")))
    check("parent escape rejected", !S.isDirectChild(dir, File(dir, "../x.txt")))
    check("subdir rejected", !S.isDirectChild(dir, File(dir, "sub/x.txt")))
    check("dir itself rejected", !S.isDirectChild(dir, dir))

    // blob 上限估算
    check("small base64 ok", !S.exceedsBlobLimit(1024, true))
    check("huge base64 rejected", S.exceedsBlobLimit(100_000_000, true))
    check("base64 payload of cap length ok", !S.exceedsBlobLimit(S.MAX_BLOB_BYTES, true))
    check("base64 well over cap rejected", S.exceedsBlobLimit(S.MAX_BLOB_BYTES * 2, true))
    check("plain at cap ok", !S.exceedsBlobLimit(S.MAX_BLOB_BYTES, false))
    check("plain over cap rejected", S.exceedsBlobLimit(S.MAX_BLOB_BYTES + 1, false))

    // 3) token 映射：旧/伪造 token 不能完成当前调用
    val m = TokenMap()
    val t1 = m.register("call1")
    m.unregister(t1)                       // call1 超时注销
    val t2 = m.register("call2")
    checkEq("stale token ignored", m.complete(t1), null)
    checkEq("forged token ignored", m.complete("forged"), null)
    checkEq("current token completes own call", m.complete(t2), "call2")
    checkEq("token one-time", m.complete(t2), null)
    val t3 = m.register("call3"); val t4 = m.register("call4")
    checkEq("concurrent calls isolated", m.complete(t4), "call4")
    checkEq("other call still pending", m.complete(t3), "call3")

    println(if (failures == 0) "p52 PASS" else "$failures FAILURES")
    if (failures > 0) kotlin.system.exitProcess(1)
}
