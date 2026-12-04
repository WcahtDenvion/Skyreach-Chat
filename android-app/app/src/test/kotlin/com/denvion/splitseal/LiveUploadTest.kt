package com.denvion.splitseal

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.Executors

class LiveUploadTest {
    private val pool = Executors.newCachedThreadPool()
    private val tried: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val notes: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @After fun stop() { pool.shutdownNow() }

    private fun store(relays: List<String>, hedgeMs: Long = 300, put: (String) -> Boolean): Pair<String?, Long> {
        val t0 = System.nanoTime()
        val home = storeOnFirstRelay(relays, pool, hedgeMs, note = { notes.add(it) }) { r -> tried.add(r); put(r) }
        return home to (System.nanoTime() - t0) / 1_000_000
    }

    @Test fun nearestAnswersInTime_onlyNearestIsUsed() {
        val (home, ms) = store(listOf("near", "far")) { Thread.sleep(50); true }
        assertEquals("near", home)
        assertEquals(listOf("near"), tried)
        assertTrue(notes.isEmpty())
        assertTrue("took $ms ms", ms < 300)
    }

    @Test fun stuckNearest_nextRelayTakesOverAfterTheHedge() {
        // The 2026-12-04 case: the nearest relay never answers (it would time out after 12 s).
        val (home, ms) = store(listOf("near", "far")) { r -> if (r == "near") { Thread.sleep(10_000); true } else { Thread.sleep(100); true } }
        assertEquals("far", home)
        assertEquals(listOf("near", "far"), tried)
        assertTrue("took $ms ms, should be about hedge + far", ms in 380..1500)
        assertTrue(notes.single().contains("hasn't answered"))
    }

    @Test fun slowNearestThatStillWinsIsHome() {
        // Nearest is late, but answers before the far one: it stays home.
        val (home, _) = store(listOf("near", "far")) { r -> if (r == "near") { Thread.sleep(500); true } else { Thread.sleep(2_000); true } }
        assertEquals("near", home)
        assertEquals(listOf("near", "far"), tried)
    }

    @Test fun nearestRefuses_nextIsTriedAtOnce() {
        val (home, ms) = store(listOf("near", "far"), hedgeMs = 5_000) { r -> r == "far" }
        assertEquals("far", home)
        assertTrue("took $ms ms, must not wait for the hedge", ms < 1_000)
        assertTrue(notes.single().contains("didn't take it"))
    }

    @Test fun anExceptionCountsAsARefusal() {
        val (home, _) = store(listOf("near", "far")) { r -> if (r == "near") error("connection reset") else true }
        assertEquals("far", home)
    }

    @Test fun noRelayTakesIt_null() {
        val (home, _) = store(listOf("a", "b", "c")) { false }
        assertNull(home)
        assertEquals(listOf("a", "b", "c"), tried)
    }

    @Test fun bothStuckThenFarFails_waitsForTheStuckOne() {
        // Far refuses after the hedge; the stuck nearest finally stores it: still a home.
        val (home, _) = store(listOf("near", "far")) { r -> if (r == "near") { Thread.sleep(800); true } else false }
        assertEquals("near", home)
    }

    @Test fun noRelays_null() {
        assertNull(store(emptyList()) { true }.first)
    }
}
