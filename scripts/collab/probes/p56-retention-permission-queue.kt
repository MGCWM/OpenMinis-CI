// p56 — audit batch 5 (34/35/36): system-permission claim/identity
// respond, terminal retention selection (AgentJobRegistry /
// UserAskCenter), ShellJobRegistry per-owner prune + atomic admission.
//
// The selection expressions are replicated verbatim in shape; the
// permission slot is replicated as the same lock-guarded state machine.

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

var checks = 0
fun ok(cond: Boolean, label: String) {
    checks++
    if (!cond) throw AssertionError("FAIL: $label")
    println("ok $checks - $label")
}

// ── 34. Claim + identity respond (OffloadPermissionManager replica) ──

class PermSlot {
    private val lock = Any()
    var pending: Any? = null; private set
    private var claimed = false
    var resumedWith: String? = null; private set

    fun show(req: Any) = synchronized(lock) { pending = req; claimed = false }
    fun claim(req: Any): Boolean = synchronized(lock) {
        if (pending !== req || claimed) false else { claimed = true; true }
    }
    fun respond(req: Any, result: String): Boolean = synchronized(lock) {
        if (pending !== req) return false
        pending = null; resumedWith = result; true
    }
    fun clearOwn(req: Any) = synchronized(lock) { if (pending === req) pending = null }
}

fun main() {
    val slot = PermSlot()
    val r1 = Any(); val r2 = Any()
    slot.show(r1)
    ok(slot.claim(r1), "first bridge claims")
    ok(!slot.claim(r1), "second bridge cannot claim same request")
    ok(!slot.respond(r2, "GRANTED"), "stale/other request respond rejected")
    ok(slot.pending === r1, "pending untouched by stale respond")
    ok(slot.respond(r1, "DENIED"), "identity respond accepted")
    ok(slot.resumedWith == "DENIED", "resumed with its own result")
    // r1 timed out, r2 now showing: r1's late bridge answer resumes nobody.
    slot.show(r2)
    ok(!slot.respond(r1, "GRANTED"), "late answer for timed-out request rejected")
    ok(slot.pending === r2, "next queued request still pending")
    slot.clearOwn(r1)
    ok(slot.pending === r2, "timeout clear only clears its own request")

    // ── 35a. AgentJobRegistry terminal retention selection ──
    data class AJ(val id: String, val active: Boolean, val finishedAt: Long)
    fun pruneAgent(jobs: List<AJ>, now: Long, ttl: Long, cap: Int): Set<String> {
        val cutoff = now - ttl
        val terminal = jobs.filter { !it.active }
        val keep = terminal.filter { it.finishedAt >= cutoff }
            .sortedByDescending { it.finishedAt }.take(cap).mapTo(HashSet()) { it.id }
        return terminal.map { it.id }.filter { it !in keep }.toSet()
    }
    val now = 10_000_000L
    val many = (1..150).map { AJ("j$it", false, now - it * 1000L) } + AJ("live", true, 0)
    val dropped = pruneAgent(many, now, 3_600_000, 100)
    ok(dropped.size == 50, "agent cap: 150 terminal -> drop 50 oldest")
    ok("j1" !in dropped && "j150" in dropped, "agent cap keeps newest")
    ok("live" !in dropped, "active never dropped")
    val old = listOf(AJ("old", false, now - 7_200_000), AJ("new", false, now - 1000))
    ok(pruneAgent(old, now, 3_600_000, 100) == setOf("old"), "agent TTL drops >1h terminal")

    // ── 35b. UserAskCenter consumed-terminal retention ──
    data class Ask(val id: String, val terminal: Boolean, val consumed: Boolean, val since: Long)
    fun pruneAsk(asks: List<Ask>, now: Long, ttl: Long, cap: Int): Set<String> {
        val ct = asks.filter { it.terminal && it.consumed }
        val keep = ct.filter { now - it.since < ttl }
            .sortedByDescending { it.since }.take(cap).mapTo(HashSet()) { it.id }
        return ct.map { it.id }.filter { it !in keep }.toSet()
    }
    val asks = (1..120).map { Ask("a$it", true, true, now - it * 1000L) } +
        Ask("pending", false, false, 0) + Ask("unconsumed-old", true, false, now - 99_000_000)
    val dAsk = pruneAsk(asks, now, 3_600_000, 100)
    ok(dAsk.size == 20, "ask cap: 120 consumed terminal -> drop 20")
    ok("pending" !in dAsk && "unconsumed-old" !in dAsk, "pending/unconsumed never pruned")
    ok(pruneAsk(listOf(Ask("x", true, true, now - 3_600_000)), now, 3_600_000, 100) == setOf("x"),
        "ask TTL boundary drops at exactly 1h")

    // ── 36a. ShellJobRegistry per-owner prune selection ──
    data class SJ(val id: String, val owner: String, val running: Boolean,
                  val finishedAt: Long, val consumed: Boolean)
    fun pruneShell(jobs: List<SJ>, owner: String, cap: Int, extra: Int): Set<String> {
        val finished = jobs.filter { it.owner == owner && !it.running }
            .sortedByDescending { it.finishedAt }
        if (finished.size <= cap) return emptySet()
        val excess = finished.drop(cap)
        val keepUnconsumed = excess.filter { !it.consumed }.take(extra).mapTo(HashSet()) { it.id }
        return excess.filter { it.id !in keepUnconsumed }.map { it.id }.toSet()
    }
    // Owner A: 25 finished (newest 20 mixed, excess 5: 3 consumed, 2 not).
    val aJobs = (1..20).map { SJ("a$it", "A", false, now - it * 1000L, true) } +
        listOf(
            SJ("ax1", "A", false, now - 21_000, true),
            SJ("ax2", "A", false, now - 22_000, false),
            SJ("ax3", "A", false, now - 23_000, true),
            SJ("ax4", "A", false, now - 24_000, false),
            SJ("ax5", "A", false, now - 25_000, true),
        )
    val bJobs = (1..30).map { SJ("b$it", "B", false, now - it * 500L, false) }
    val dShell = pruneShell(aJobs + bJobs, "A", 20, 20)
    ok(dShell == setOf("ax1", "ax3", "ax5"), "shell prune: consumed excess dropped, unconsumed kept")
    ok(dShell.none { it.startsWith("b") }, "shell prune never touches other owner")
    // Unconsumed hard bound: 20 + 30 unconsumed excess -> keep 20 extra.
    val manyUnconsumed = (1..50).map { SJ("u$it", "A", false, now - it * 1000L, false) }
    ok(pruneShell(manyUnconsumed, "A", 20, 20).size == 10, "unconsumed hard bound drops oldest past extra")
    ok(pruneShell(aJobs.take(20), "A", 20, 20).isEmpty(), "at cap: nothing pruned")

    // ── 36b. Atomic admission: 16 concurrent starts, cap 4 ──
    val jobs = ConcurrentHashMap<String, String>() // id -> owner, all RUNNING
    val startLock = Any(); val seq = AtomicInteger(0); val admitted = AtomicInteger(0)
    val pool = Executors.newFixedThreadPool(16)
    val latch = CountDownLatch(16)
    repeat(16) {
        pool.execute {
            val job = synchronized(startLock) {
                val running = jobs.values.count { it == "A" }
                if (running >= 4) null else "sj-${seq.incrementAndGet()}".also { jobs[it] = "A" }
            }
            if (job != null) admitted.incrementAndGet()
            latch.countDown()
        }
    }
    latch.await(10, TimeUnit.SECONDS); pool.shutdown()
    ok(admitted.get() == 4, "concurrent admission stops exactly at cap 4 (got ${admitted.get()})")

    println("ALL $checks CHECKS PASS")
}
