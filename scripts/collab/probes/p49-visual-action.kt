// p49 — visual_agent 纯逻辑探针：动作 JSON 解析 / 坐标换算 / 停手判定
// 逻辑与 agent/visual/VisualAction.kt 逐字一致（去掉 package 行），改一处同步另一处。
// 语义决定（断言验证）：
//   1) 模型回复可带散文/代码围栏：取第一个平衡 {...}（字符串感知）解析
//   2) 未知 type / 缺必填字段 -> null，绝不猜动作；坐标钳制 0..1000
//   3) max_steps 默认 30、上限 100；wait 默认 1000ms、上限 10000ms
//   4) 连续 3 张截图与前一张相同（3 次动作无变化）判停，变化即清零

import kotlin.math.roundToInt

/**
 * [visual-agent] Pure logic for the `visual_agent` tool: the action the
 * vision model emits each step, its parsing, coordinate conversion and the
 * stop conditions. No Android / org.json dependency on purpose — this file
 * is replicated by `scripts/collab/probes/p49-visual-action.kt` and run
 * there with semantic assertions (DECISIONS D3). Keep the two in sync.
 *
 * Coordinates are normalized 0..1000 on both axes (AutoGLM convention), so
 * the model never needs the device's pixel size and a screenshot scaled
 * for transport maps back exactly.
 */
data class VisualAction(
    val type: String,
    val x: Int? = null,
    val y: Int? = null,
    val x2: Int? = null,
    val y2: Int? = null,
    val text: String? = null,
    val ms: Long? = null,
    val reason: String? = null,
) {
    /** One-line, audit-safe summary: typed text is reported by length only. */
    fun summary(): String = when (type) {
        "tap" -> "tap($x,$y)"
        "swipe" -> "swipe($x,$y->$x2,$y2)"
        "input" -> "input(${text?.length ?: 0} chars)"
        "wait" -> "wait(${ms ?: 0}ms)"
        "done", "fail" -> "$type: ${reason.orEmpty()}".trim()
        else -> type
    }
}

object VisualActionLogic {
    val TYPES = setOf("tap", "swipe", "input", "back", "home", "wait", "done", "fail")

    const val DEFAULT_MAX_STEPS = 30
    const val MAX_MAX_STEPS = 100
    const val MAX_WAIT_MS = 10_000L
    const val DEFAULT_WAIT_MS = 1_000L

    /** Steps actually allowed: default 30, hard cap 100, at least 1. */
    fun clampMaxSteps(requested: Int?): Int =
        (requested ?: DEFAULT_MAX_STEPS).coerceIn(1, MAX_MAX_STEPS)

    /** Normalized 0..1000 -> pixel in [0, size-1]. */
    fun denormalize(v: Int, size: Int): Int {
        if (size <= 1) return 0
        return (v.coerceIn(0, 1000) / 1000f * (size - 1)).roundToInt().coerceIn(0, size - 1)
    }

    /** Pixel -> normalized 0..1000 (for reporting node centers to the model). */
    fun normalize(px: Int, size: Int): Int {
        if (size <= 1) return 0
        return (px.toFloat() / (size - 1) * 1000f).roundToInt().coerceIn(0, 1000)
    }

    /**
     * Parse the model's reply into a [VisualAction], or null when it does
     * not carry a usable action. Models wrap JSON in prose / code fences
     * despite instructions, so the first balanced `{...}` object is
     * extracted (string-aware) and read as a flat field map. Unknown types
     * and missing required fields are null, never a guessed action.
     */
    fun parseAction(raw: String): VisualAction? {
        val obj = extractFirstObject(raw) ?: return null
        val fields = parseFlatObject(obj) ?: return null
        val type = (fields["type"] as? String)?.trim()?.lowercase() ?: return null
        if (type !in TYPES) return null
        fun coord(key: String): Int? =
            (fields[key] as? Number)?.toDouble()?.roundToInt()?.coerceIn(0, 1000)
        val action = VisualAction(
            type = type,
            x = coord("x"), y = coord("y"),
            x2 = coord("x2"), y2 = coord("y2"),
            text = fields["text"] as? String,
            ms = (fields["ms"] as? Number)?.toLong()?.coerceIn(0, MAX_WAIT_MS),
            reason = (fields["reason"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
        )
        return when (type) {
            "tap" -> action.takeIf { it.x != null && it.y != null }
            "swipe" -> action.takeIf { it.x != null && it.y != null && it.x2 != null && it.y2 != null }
            "input" -> action.takeIf { !it.text.isNullOrEmpty() }
            "wait" -> action.copy(ms = action.ms ?: DEFAULT_WAIT_MS)
            else -> action
        }
    }

    /** First balanced {...} in [raw], honoring string literals and escapes. */
    fun extractFirstObject(raw: String): String? {
        val start = raw.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until raw.length) {
            val c = raw[i]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                !inString && c == '{' -> depth++
                !inString && c == '}' -> {
                    depth--
                    if (depth == 0) return raw.substring(start, i + 1)
                }
            }
        }
        return null
    }

    /**
     * Flat JSON object -> field map. Values: string / number / boolean /
     * null; a nested object or array value is skipped (recorded as null)
     * rather than failing the whole parse — models add stray fields.
     */
    fun parseFlatObject(obj: String): Map<String, Any?>? {
        val s = obj.trim()
        if (!s.startsWith("{") || !s.endsWith("}")) return null
        val out = LinkedHashMap<String, Any?>()
        var i = 1
        fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }
        skipWs()
        if (i < s.length && s[i] == '}') return out
        while (i < s.length) {
            skipWs()
            val key = readString(s, i) ?: return null
            i = key.second
            skipWs()
            if (i >= s.length || s[i] != ':') return null
            i++
            skipWs()
            if (i >= s.length) return null
            when (s[i]) {
                '"' -> {
                    val v = readString(s, i) ?: return null
                    out[key.first] = v.first
                    i = v.second
                }
                '{', '[' -> {
                    i = skipBalanced(s, i) ?: return null
                    out[key.first] = null
                }
                else -> {
                    var j = i
                    while (j < s.length && s[j] != ',' && s[j] != '}') j++
                    val lit = s.substring(i, j).trim()
                    out[key.first] = when (lit) {
                        "true" -> true
                        "false" -> false
                        "null" -> null
                        else -> lit.toDoubleOrNull() ?: return null
                    }
                    i = j
                }
            }
            skipWs()
            if (i < s.length && s[i] == ',') { i++; continue }
            if (i < s.length && s[i] == '}') return out
            return null
        }
        return null
    }

    /** JSON string at [start] (the opening quote) -> value + index past it. */
    private fun readString(s: String, start: Int): Pair<String, Int>? {
        if (start >= s.length || s[start] != '"') return null
        val sb = StringBuilder()
        var i = start + 1
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> return sb.toString() to (i + 1)
                c == '\\' -> {
                    if (i + 1 >= s.length) return null
                    when (val e = s[i + 1]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (i + 5 >= s.length) return null
                            val hex = s.substring(i + 2, i + 6)
                            sb.append(hex.toIntOrNull(16)?.toChar() ?: return null)
                            i += 4
                        }
                        else -> sb.append(e)
                    }
                    i += 2
                }
                else -> { sb.append(c); i++ }
            }
        }
        return null
    }

    /** Index just past the balanced {...} / [...] starting at [start]. */
    private fun skipBalanced(s: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        var i = start
        while (i < s.length) {
            val c = s[i]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                !inString && (c == '{' || c == '[') -> depth++
                !inString && (c == '}' || c == ']') -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
            i++
        }
        return null
    }

    /** FNV-1a over sampled bytes: cheap screen-identity hash for stuck detection. */
    fun screenHash(bytes: ByteArray): Long {
        var hash = -3750763034362895579L // FNV offset basis
        val step = maxOf(1, bytes.size / 8192)
        var i = 0
        while (i < bytes.size) {
            hash = hash xor (bytes[i].toLong() and 0xFF)
            hash *= 1099511628211L // FNV prime
            i += step
        }
        return hash xor bytes.size.toLong()
    }

    /** Cap the UI-tree text fed to the model, marking the cut. */
    fun truncateUiDump(text: String, maxChars: Int = 4000): String =
        if (text.length <= maxChars) text
        else text.take(maxChars) + "\n…[ui dump truncated]"

    /** The per-step user prompt. The screenshot rides as an image part. */
    fun buildStepPrompt(
        task: String,
        step: Int,
        maxSteps: Int,
        foregroundPackage: String?,
        history: List<String>,
        uiDump: String,
        retryNote: String? = null,
    ): String = buildString {
        appendLine("Task: $task")
        appendLine("Step $step of at most $maxSteps. The screenshot shows the current screen.")
        if (!foregroundPackage.isNullOrBlank()) {
            appendLine("Foreground app package: $foregroundPackage")
        }
        if (history.isNotEmpty()) {
            appendLine("Actions already taken:")
            history.forEach { appendLine("- $it") }
        }
        if (uiDump.isNotBlank()) {
            appendLine("Visible UI elements (text/desc, center in 0-1000 coordinates, flags):")
            appendLine(truncateUiDump(uiDump))
        }
        if (retryNote != null) appendLine(retryNote)
        appendLine("Never tap the Minis app icon itself; if Minis is in the foreground, go home first.")
        appendLine("If the target is not on this screen, swipe to the app drawer or another page instead of tapping unrelated icons.")
        append("Reply with exactly one JSON action object and nothing else.")
    }
}

/**
 * Stuck detection: [onScreen] returns true once [limit] consecutive
 * screenshots are identical to their predecessor — i.e. that many actions
 * in a row changed nothing on screen. Any change resets the streak.
 */
class NoChangeTracker(private val limit: Int = 3) {
    private var lastHash: Long? = null
    private var streak = 0

    fun onScreen(hash: Long): Boolean {
        streak = if (hash == lastHash) streak + 1 else 0
        lastHash = hash
        return streak >= limit
    }
}

fun main() {
    var checks = 0
    fun eq(actual: Any?, expected: Any?, label: String) {
        checks++
        check(actual == expected) { "FAIL $label: expected=$expected actual=$actual" }
    }
    fun ok(cond: Boolean, label: String) { checks++; check(cond) { "FAIL $label" } }

    // 解析：裸 JSON / 围栏+散文 / 浮点坐标 / 越界钳制
    eq(VisualActionLogic.parseAction("""{"type":"tap","x":500,"y":250}"""),
        VisualAction("tap", x = 500, y = 250), "bare tap")
    eq(VisualActionLogic.parseAction("I will tap.\n```json\n{\"type\":\"tap\",\"x\":10,\"y\":20}\n```"),
        VisualAction("tap", x = 10, y = 20), "fenced tap")
    eq(VisualActionLogic.parseAction("""{"type":"tap","x":499.6,"y":-5}""")?.x, 500, "float rounds")
    eq(VisualActionLogic.parseAction("""{"type":"tap","x":1200,"y":250}""")?.x, 1000, "coord clamps")
    eq(VisualActionLogic.parseAction("""{"type":"swipe","x":500,"y":800,"x2":500,"y2":200}""")?.y2, 200, "swipe")
    eq(VisualActionLogic.parseAction("""{"type":"input","text":"hi \"there\" \u4e16\u754c"}""")?.text,
        "hi \"there\" \u4e16\u754c", "input escapes")
    eq(VisualActionLogic.parseAction("""{"type":"input","text":"a}b{c"}""")?.text, "a}b{c", "braces in string")
    eq(VisualActionLogic.parseAction("""{"type":"done","reason":"opened settings"}""")?.reason,
        "opened settings", "done reason")
    eq(VisualActionLogic.parseAction("""{"type":"wait"}""")?.ms, 1000L, "wait default")
    eq(VisualActionLogic.parseAction("""{"type":"wait","ms":99999}""")?.ms, 10000L, "wait cap")
    eq(VisualActionLogic.parseAction("""{"type":"back","extra":{"nested":1}}""")?.type, "back", "nested skipped")

    // 解析失败：不猜
    eq(VisualActionLogic.parseAction("no json here"), null, "no json")
    eq(VisualActionLogic.parseAction("""{"type":"explode","x":1,"y":2}"""), null, "unknown type")
    eq(VisualActionLogic.parseAction("""{"type":"tap","x":1}"""), null, "tap missing y")
    eq(VisualActionLogic.parseAction("""{"type":"input","text":""}"""), null, "input empty")
    eq(VisualActionLogic.parseAction("""{"x":1,"y":2}"""), null, "missing type")
    eq(VisualActionLogic.parseAction("""{"type":"tap","x":"500","y":2}"""), null, "string coord rejected")
    eq(VisualActionLogic.parseAction("""{"type":"tap","x":1,"y":2"""), null, "unbalanced")

    // 坐标换算
    eq(VisualActionLogic.denormalize(0, 1080), 0, "denorm 0")
    eq(VisualActionLogic.denormalize(1000, 1080), 1079, "denorm max")
    eq(VisualActionLogic.denormalize(500, 1081), 540, "denorm mid")
    eq(VisualActionLogic.normalize(1079, 1080), 1000, "norm max")
    eq(VisualActionLogic.normalize(0, 1080), 0, "norm 0")

    // 步数钳制
    eq(VisualActionLogic.clampMaxSteps(null), 30, "steps default")
    eq(VisualActionLogic.clampMaxSteps(500), 100, "steps cap")
    eq(VisualActionLogic.clampMaxSteps(0), 1, "steps floor")
    eq(VisualActionLogic.clampMaxSteps(7), 7, "steps passthrough")

    // 停手判定：3 次无变化停，变化清零
    val t = NoChangeTracker(3)
    eq(t.onScreen(11), false, "first screen")
    eq(t.onScreen(11), false, "unchanged 1")
    eq(t.onScreen(11), false, "unchanged 2")
    eq(t.onScreen(11), true, "unchanged 3 stops")
    val t2 = NoChangeTracker(3)
    t2.onScreen(1); t2.onScreen(1); t2.onScreen(1)
    eq(t2.onScreen(2), false, "change resets")
    eq(t2.onScreen(2), false, "after reset 1")

    // 画面哈希：同内容同哈希，异内容异哈希
    val a = ByteArray(10000) { (it % 251).toByte() }
    val b = a.copyOf(); b[5000] = 99
    eq(VisualActionLogic.screenHash(a), VisualActionLogic.screenHash(a.copyOf()), "hash stable")
    ok(VisualActionLogic.screenHash(a) != VisualActionLogic.screenHash(b), "hash differs")

    // ui dump 截断 + prompt 组装
    eq(VisualActionLogic.truncateUiDump("short"), "short", "dump short")
    ok(VisualActionLogic.truncateUiDump("x".repeat(5000)).endsWith("[ui dump truncated]"), "dump truncated")
    val prompt = VisualActionLogic.buildStepPrompt("open settings", 2, 30, "com.example",
        listOf("tap(500,500)"), "\"Settings\" center=(500,300) clickable")
    ok(prompt.contains("Task: open settings") && prompt.contains("Step 2 of at most 30") &&
        prompt.contains("com.example") && prompt.contains("tap(500,500)"), "prompt assembled")

    // audit 摘要不带输入原文
    eq(VisualAction("input", text = "secret123").summary(), "input(9 chars)", "summary hides text")

    println("p49 PASS: $checks checks")
}
