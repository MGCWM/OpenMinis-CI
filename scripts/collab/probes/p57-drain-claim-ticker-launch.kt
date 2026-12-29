// p57 — audit batch 6 (41/42/43): drain slot claim, UserAsk ticker
// exit/begin ordering, Launch Session New Chat gating.
//
// 41/42 replicate the lock-guarded state machines in shape (the real
// code is Android/coroutine-bound); 43 is a pure decision table.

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

// ── 41. Drain reservation accounting (AgentJobRegistry replica) ─────

class DrainSim(val cap: Int) {
    val lock = Any()
    val queue = mutableListOf<String>()          // parent ids waiting
    var running = 0                              // registered active jobs (one parent)
    val reservations = mutableListOf<Long>()     // claim timestamps
    var now = 0L
    val ttl = 120_000L

    fun liveLocked(): Int {
        reservations.removeAll { now - it >= ttl }
        return reservations.size
    }
    fun canStart(): Boolean = synchronized(lock) { running + liveLocked() < cap }

    /** One drain pass: pick+claim atomically, starter outside the lock. */
    fun drain(starter: () -> Boolean): Boolean {
        val picked = synchronized(lock) {
            if (queue.isEmpty() || running + liveLocked() >= cap) false
            else { queue.removeAt(0); reservations.add(now); true }
        }
        if (!picked) return false
        val started = starter()
        if (!started) synchronized(lock) {
            if (reservations.isNotEmpty()) reservations.removeAt(reservations.lastIndex)
        }
        return started
    }

    /** register(): job counts itself, oldest claim materialises. */
    fun register() = synchronized(lock) {
        running++
        if (reservations.isNotEmpty()) reservations.removeAt(0)
    }
}

fun part41() {
    // cap 3, running 2, backlog 5: concurrent drains start exactly 1.
    val sim = DrainSim(3)
    sim.running = 2
    repeat(5) { sim.queue.add("p") }
    val started = AtomicInteger(0)
    val pool = Executors.newFixedThreadPool(8)
    val gate = CountDownLatch(1)
    val done = CountDownLatch(8)
    repeat(8) {
        pool.execute {
            gate.await()
            // Starter launches async work and returns before registering.
            if (sim.drain { Thread.sleep(5); true }) started.incrementAndGet()
            done.countDown()
        }
    }
    gate.countDown()
    ok(done.await(10, TimeUnit.SECONDS), "41 concurrent drains finish")
    pool.shutdown()
    ok(started.get() == 1, "41 exactly one drain claims the last slot (got ${started.get()})")
    ok(!sim.canStart(), "41 claim counts against cap before registration")
    sim.register()
    ok(sim.running == 3 && sim.reservations.isEmpty(), "41 register materialises the claim")
    ok(!sim.canStart(), "41 still full after registration")

    // Failed start hands the claim back.
    val sim2 = DrainSim(3); sim2.running = 2; sim2.queue.add("p"); sim2.queue.add("p")
    ok(!sim2.drain { false }, "41 failed starter reported")
    ok(sim2.canStart(), "41 failed start releases the claim")
    ok(sim2.drain { true }, "41 next entry can drain after release")

    // Claim expiry: starter said true but never registered.
    val sim3 = DrainSim(3); sim3.running = 2; sim3.queue.add("p")
    ok(sim3.drain { true }, "41 drain claims")
    ok(!sim3.canStart(), "41 unregistered claim blocks")
    sim3.now += sim3.ttl
    ok(sim3.canStart(), "41 expired claim frees the slot")
}

// ── 42. Ticker exit vs begin ordering (UserAskCenter replica) ───────

class AskSim {
    val lock = Any()
    var pending = 0
    var tickJobActive = false
    var tickersStarted = 0

    fun begin() {
        synchronized(lock) { pending++ }
        startTicking()
    }
    fun startTicking() { synchronized(lock) {
        if (!tickJobActive) { tickJobActive = true; tickersStarted++ }
    } }
    /** Ticker loop exit decision, as patched: under the lock. */
    fun tickerExitCheck(): Boolean = synchronized(lock) {
        if (pending == 0) { tickJobActive = false; true } else false
    }
}

fun part42() {
    // Order A: ticker exit first, then begin -> fresh ticker.
    val a = AskSim(); a.tickJobActive = true
    ok(a.tickerExitCheck(), "42A ticker exits with none pending")
    a.begin()
    ok(a.tickJobActive && a.tickersStarted == 1, "42A begin after exit starts fresh ticker")

    // Order B: begin first, ticker check sees pending -> stays alive.
    val b = AskSim(); b.tickJobActive = true
    b.begin()
    ok(!b.tickerExitCheck() && b.tickJobActive, "42B pending ask keeps ticker alive")
    ok(b.tickersStarted == 0, "42B no duplicate ticker")

    // Concurrent stress: after every begin, a ticker must be active
    // whenever pending > 0 once both sides settle.
    var bad = 0
    repeat(200) {
        val sim = AskSim(); sim.tickJobActive = true
        val pool = Executors.newFixedThreadPool(2)
        val gate = CountDownLatch(1); val done = CountDownLatch(2)
        pool.execute { gate.await(); sim.tickerExitCheck(); done.countDown() }
        pool.execute { gate.await(); sim.begin(); done.countDown() }
        gate.countDown(); done.await(5, TimeUnit.SECONDS); pool.shutdown()
        if (sim.pending > 0 && !sim.tickJobActive) bad++
    }
    ok(bad == 0, "42 concurrent exit/begin never strands a pending ask (bad=$bad)")
}

// ── 43. New Chat resume gating decision table ───────────────────────

fun bounce(firstStart: Boolean, userLeft: Boolean, mode: Int): Boolean =
    !firstStart && userLeft && mode == 2

fun part43() {
    ok(bounce(false, true, 2), "43 Home/recents return + New Chat -> bounce")
    ok(!bounce(false, false, 2), "43 external-activity return -> no bounce")
    ok(!bounce(true, true, 2), "43 first start (cold/recreate) -> no bounce")
    ok(!bounce(false, true, 0), "43 Auto mode -> no bounce")
    ok(!bounce(false, true, 1), "43 Last Session mode -> no bounce")
    ok(!bounce(false, true, 3), "43 Home mode -> no bounce")
}

fun main() { part41(); part42(); part43(); println("p57: $checks checks PASS") }
