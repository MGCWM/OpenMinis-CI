// p34 — fix34 离析探针：GoogleAuthRouter 域名清单改配置项的纯匹配逻辑
// 纯 Kotlin/JVM，无 Android 依赖。正式代码里 GoogleAuthHosts 将与此逻辑一致。
// 语义决定（待断言验证）：
//   1) 生效清单 = 内置默认清单 ∪ 用户自定义清单（自定义只能追加，不能删默认项，
//      避免用户写错清单把 Google OAuth 打回 TLS 被掐的老路）
//   2) 自定义清单是自由文本：逗号/分号/空白/换行分隔，可粘整条 URL、
//      可带 *. 或前导点、可带端口/路径/尾点，全部归一化
//   3) 匹配规则与现网一致：host == entry 或 host 以 ".entry" 结尾（子域匹配）
import java.net.URI

object GoogleAuthHostsLogic {
    val DEFAULT_HOSTS = listOf(
        "accounts.google.com",
        "signin.google.com",
        "myaccount.google.com",
        "oauth2.googleapis.com",
        "accounts.youtube.com",
        "www.google.com",
        "ssl.google.com",
        "www.gstatic.com",
        "www.recaptcha.net",
        "clients2.google.com",
        "play.google.com",
    )

    /** 单条归一化：非法返回 null。 */
    fun normalizeEntry(raw: String?): String? {
        var s = raw?.trim()?.lowercase() ?: return null
        if (s.isEmpty()) return null
        // 粘进来的是整条 URL 时只取 host 段
        val scheme = s.indexOf("://")
        if (scheme >= 0) s = s.substring(scheme + 3)
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        s = s.substringBefore(':')              // 去端口
        if (s.startsWith("*.")) s = s.substring(2)
        s = s.trim('.')                          // 前导点 / 尾点（FQDN 尾点）
        if (s.isEmpty() || s.contains(' ') || s.contains("..")) return null
        // 护栏1：必须至少两级。单标签(com/cn/localhost)会被 endsWith(".com") 匹配，
        // 写 "com" 等于把全部 .com 站点当 Google auth host -> 全站走 OAuth 代理借用。
        if (!s.contains('.')) return null
        // 护栏2：只收 ASCII。URI.host 返回的是 punycode(xn--...)，中文域名存原文永远匹配不上。
        if (s.any { it.code > 127 }) return null
        // 每段 label：[a-z0-9-]，不以 - 开头/结尾
        val labels = s.split('.')
        if (labels.any { it.isEmpty() || !it.all { c -> c.isLetterOrDigit() || c == '-' } ||
                it.startsWith('-') || it.endsWith('-') }) return null
        return s
    }

    /** 自由文本 -> 归一化清单（去重保序）。 */
    fun parseCustom(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',', ';', ' ', '\t', '\n', '\r')
            .mapNotNull { normalizeEntry(it) }
            .distinct()
    }

    /** 生效清单 = 默认 ∪ 自定义（去重保序）。 */
    fun effectiveHosts(customRaw: String?): List<String> =
        (DEFAULT_HOSTS + parseCustom(customRaw)).distinct()

    /** 从 URL 取 host 并归一化；取不到返回 null。裸 host 输入也接受。 */
    fun extractHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val byUri = runCatching { URI(url.trim()).host }.getOrNull()
        return normalizeEntry(byUri ?: url)
    }

    fun hostMatches(host: String, hosts: List<String>): Boolean =
        hosts.any { host == it || host.endsWith(".$it") }

    fun isAuthUrl(url: String?, customRaw: String?): Boolean {
        val host = extractHost(url) ?: return false
        return hostMatches(host, effectiveHosts(customRaw))
    }
}

// ---------------- 断言 ----------------
var failures = 0
fun check(name: String, actual: Boolean, expected: Boolean) {
    if (actual != expected) { failures++; println("FAIL $name: got $actual want $expected") }
    else println("ok   $name")
}
fun <T> checkEq(name: String, actual: T, expected: T) {
    if (actual != expected) { failures++; println("FAIL $name: got $actual want $expected") }
    else println("ok   $name")
}

fun main() {
    val L = GoogleAuthHostsLogic
    // A. 默认清单回归（custom 为空时行为必须与现网逐条一致）
    for (h in L.DEFAULT_HOSTS) {
        check("default exact $h", L.isAuthUrl("https://$h/x", null), true)
        check("default sub $h", L.isAuthUrl("https://a.b.$h/x", null), true)
    }
    check("bare google.com not listed", L.isAuthUrl("https://google.com/", null), false)
    check("mail.google.com not listed", L.isAuthUrl("https://mail.google.com/", null), false)
    check("suffix attack evil.com", L.isAuthUrl("https://accounts.google.com.evil.com/", null), false)
    check("prefix fake host", L.isAuthUrl("https://fakeaccounts.google.com/", null), false)
    check("null url", L.isAuthUrl(null, null), false)
    check("empty url", L.isAuthUrl("", null), false)
    check("uppercase URL", L.isAuthUrl("https://ACCOUNTS.GOOGLE.COM/", null), true)
    check("port in URL", L.isAuthUrl("https://accounts.google.com:443/o/oauth2", null), true)
    check("trailing dot FQDN", L.isAuthUrl("https://accounts.google.com./", null), true)

    // B. 自定义清单解析
    checkEq("parse mixed text",
        L.parseCustom(" Example.COM , https://auth.example.org/login ; *.corp.internal\nlogin.corp.internal:8443 "),
        listOf("example.com", "auth.example.org", "corp.internal", "login.corp.internal"))
    checkEq("parse drops junk",
        L.parseCustom(" , ;; http:// a_b.com -bad.com a..b.com ok.com ok.com "),
        listOf("ok.com"))
    checkEq("parse null", L.parseCustom(null), emptyList<String>())

    // C. 自定义生效（追加语义：默认仍在，自定义子域可匹配）
    val custom = "sso.mycompany.cn, accounts.google.com"
    check("custom exact", L.isAuthUrl("https://sso.mycompany.cn/login", custom), true)
    check("custom sub", L.isAuthUrl("https://id.sso.mycompany.cn/", custom), true)
    check("custom does not widen to parent", L.isAuthUrl("https://mycompany.cn/", custom), false)
    check("defaults survive custom", L.isAuthUrl("https://play.google.com/store", custom), true)
    checkEq("effective dedup size", L.effectiveHosts(custom).size, L.DEFAULT_HOSTS.size + 1)

    // D. 护栏（p34x 补测发现的真实漏洞）
    checkEq("guard: TLD rejected", L.parseCustom("com"), emptyList<String>())
    checkEq("guard: TLD via *. rejected", L.parseCustom("*.com"), emptyList<String>())
    check("guard: evil.com not widened", L.isAuthUrl("https://evil.com/", "com"), false)
    check("guard: example.cn not widened", L.isAuthUrl("https://example.cn/", "cn"), false)
    checkEq("guard: non-ASCII rejected", L.parseCustom("中文.com"), emptyList<String>())
    checkEq("guard: localhost rejected", L.parseCustom("localhost"), emptyList<String>())
    checkEq("guard: ipv4 still ok", L.parseCustom("1.2.3.4"), listOf("1.2.3.4"))

    println(if (failures == 0) "ALL PASS" else "$failures FAILURES")
}
