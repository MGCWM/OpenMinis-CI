// p54 — audit batch 2: AgentJobRegistry atomic finish claim +
// UserAsk deferred write-before-consume ordering.
//
// AgentJobRegistry.update/claimFinish use StateFlow.update (CAS loop);
// replicated here with AtomicReference.updateAndGet, same semantics:
// the transform may re-run under contention and only the final run's
// capture counts. deliverDeferredLocked's ordering is replicated as a
// small state machine over fake store/transcript.

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

var checks = 0
fun ok(cond: Boolean, label: String) {
    checks++
    if (!cond) throw AssertionError("FAIL: $label")
    println("ok $checks - $label")
}

// ── 1. Atomic terminal claim (AgentJobRegistry.claimFinish replica) ──

data class Job(val state: String, val result: String? = null) {
    val isActive get() = state == "PENDING" || state == "RUNNING"
}

class Registry {
    val jobs = AtomicReference(mapOf("j1" to Job("RUNNING")))
    val callbacks = AtomicInteger(0)
    val completions = AtomicInteger(0)

    fun claimFinish(jobId: String, state: String, result: String?): Job? {
        var claimed: Job? = null
        jobs.updateAndGet { map ->
            val cur = map[jobId]
            if (cur == null || !cur.isActive) {
                claimed = null
                map
            } else {
                val next = cur.copy(state = state, result = result)
                claimed = next
                map + (jobId to next)
            }
        }
        return claimed
    }

    fun finish(jobId: String, state: String, result: String?): Boolean {
        claimFinish(jobId, state, result) ?: return false
        callbacks.incrementAndGet()   // hook + runThen
        completions.incrementAndGet() // _completions.tryEmit
        return true
    }
}

fun raceFinish() {
    repeat(50) { round ->
        val reg = Registry()
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val wins = AtomicInteger(0)
        val states = listOf("DONE", "CANCELLED", "TIMEOUT", "FAILED")
        repeat(8) { i ->
            pool.execute {
                start.await()
                if (reg.finish("j1", states[i % states.size], "r$i")) wins.incrementAndGet()
            }
        }
        start.countDown()
        pool.shutdown()
        check(pool.awaitTermination(10, TimeUnit.SECONDS))
        ok(wins.get() == 1, "round $round: exactly one finish winner")
        ok(reg.callbacks.get() == 1 && reg.completions.get() == 1,
            "round $round: hook/callback fired once")
        val final = reg.jobs.get().getValue("j1")
        ok(!final.isActive && final.result != null, "round $round: terminal state + result kept")
        ok(!reg.finish("j1", "DONE", "late"), "round $round: late finish is a no-op")
    }
    // Unknown job: no claim, no callback.
    val reg = Registry()
    ok(!reg.finish("nope", "DONE", null) && reg.callbacks.get() == 0, "unknown job finish no-op")
}

// ── 2. Deferred delivery ordering (deliverDeferredLocked replica) ──

class FakeStore {
    val records = ConcurrentHashMap<String, String>() // requestId -> answer json
    fun save(id: String, json: String) { records[id] = json }
    fun remove(id: String) { records.remove(id) }
}

class FakeTranscript(var failWrites: Int) {
    val written = mutableListOf<String>()
    fun replaceToolResult(json: String): Boolean {
        if (failWrites > 0) { failWrites--; throw RuntimeException("transient DB failure") }
        written += json
        return true
    }
}

/** Mirrors the patched deliverDeferredLocked order. Returns delivered json or null. */
fun deliverDeferred(store: FakeStore, transcript: FakeTranscript, consumed: AtomicReference<Boolean>): String? {
    if (consumed.get()) return null
    val json = store.records["r1"] ?: return null
    // write FIRST (throws on transient failure: record + unconsumed survive)
    transcript.replaceToolResult(json)
    // consume/remove only after the write lands
    consumed.set(true)
    store.remove("r1")
    return json
}

fun deferredOrdering() {
    val store = FakeStore().apply { save("r1", """{"answer":"yes"}""") }
    val transcript = FakeTranscript(failWrites = 2)
    val consumed = AtomicReference(false)

    repeat(2) { attempt ->
        val threw = runCatching { deliverDeferred(store, transcript, consumed) }.isFailure
        ok(threw, "attempt ${attempt + 1}: write failure surfaces")
        ok(store.records.containsKey("r1"), "attempt ${attempt + 1}: record kept for retry")
        ok(!consumed.get(), "attempt ${attempt + 1}: not consumed before write lands")
        ok(transcript.written.isEmpty(), "attempt ${attempt + 1}: nothing half-written")
    }
    val done = deliverDeferred(store, transcript, consumed)
    ok(done != null && transcript.written.size == 1, "retry succeeds, answer written once")
    ok(consumed.get() && !store.records.containsKey("r1"), "consumed + record removed after write")
    ok(deliverDeferred(store, transcript, consumed) == null && transcript.written.size == 1,
        "second delivery is a no-op (exactly once)")
}

fun main() {
    raceFinish()
    deferredOrdering()
    println("p54 PASS: $checks checks")
}
