package com.denvion.splitseal

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** How long the nearest relay gets to store a live segment before the next relay gets it too. */
internal const val LIVE_HEDGE_MS = 1200L

/**
 * Store one live segment on the first relay that takes it (its "home"), nearest first.
 *
 * If the nearest relay hasn't answered within [hedgeMs] (a dead kept-alive connection, a lost
 * packet, a busy relay), the next relay gets the same piece at the same time, and whichever stores
 * it first is home. The slow upload is left to finish or time out on its own. A relay that fails
 * outright hands over at once.
 *
 * Before this, a stuck upload waited out its own timeouts (4 s connect + 8 s read) before the next
 * relay was tried, and that held the whole live: on 2026-12-04 one stuck piece stopped a live for
 * 13 s and the 28 segments queued behind it were dropped for every viewer.
 *
 * Storing a piece on two relays is harmless: a relay answers "exists" to a piece it has, and the
 * relays copy pieces to each other anyway.
 *
 * [put] uploads to one relay and says whether it was stored; [note] gets a line at each hand-over.
 * Returns the home relay, or null when no relay took the piece.
 */
internal fun storeOnFirstRelay(
    relays: List<String>,
    pool: ExecutorService,
    hedgeMs: Long = LIVE_HEDGE_MS,
    note: (String) -> Unit = {},
    put: (String) -> Boolean,
): String? {
    if (relays.isEmpty()) return null
    val done = ExecutorCompletionService<Pair<String, Boolean>>(pool)
    val t0 = System.nanoTime()
    fun ms() = (System.nanoTime() - t0) / 1_000_000
    var next = 0
    var inFlight = 0
    fun send() {
        val r = relays[next++]
        inFlight++
        done.submit(Callable { r to runCatching { put(r) }.getOrDefault(false) })
    }
    send()
    while (inFlight > 0) {
        // While another relay is left, wait only hedgeMs for an answer; after that, for any answer.
        val f = if (next < relays.size) done.poll(hedgeMs, TimeUnit.MILLISECONDS) else done.take()
        if (f == null) {
            note("${relays[next - 1]} hasn't answered in ${ms()} ms: sending to ${relays[next]} too")
            send()
            continue
        }
        inFlight--
        val (r, ok) = f.get()
        if (ok) return r
        if (next < relays.size) {
            note("$r didn't take it (${ms()} ms): trying ${relays[next]}")
            send()
        }
    }
    return null
}
