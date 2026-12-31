package io.nekohasekai.sagernet.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiPathLinkTest {
    @Test
    fun lateCallbacksCannotRetireReplacementWifi() {
        val wifi = MultiPathLink<Long>(1)
        wifi.available(10L, true)
        val first = wifi.generation
        wifi.available(11L, true)
        assertFalse(wifi.lost(10L))
        assertFalse(wifi.blocked(10L, true))
        assertFalse(wifi.capabilities(10L, false))
        assertTrue(wifi.generation > first)
        assertEquals(11L, wifi.network)
    }

    @Test
    fun validationAndRestorationRequireFreshGeneration() {
        val cell = MultiPathLink<Long>(0)
        cell.available(1L, false)
        assertEquals(0L, cell.generation)
        cell.capabilities(1L, true)
        val first = cell.generation
        assertTrue(first > 0)
        cell.capabilities(1L, true)
        assertEquals(first, cell.generation)
        cell.blocked(1L, true)
        assertEquals(0L, cell.generation)
        cell.blocked(1L, false)
        assertTrue(cell.generation > first)
        val second = cell.generation
        cell.lost(1L)
        assertEquals(0L, cell.generation)
        cell.available(1L, true)
        assertTrue(cell.generation > second)
        cell.clear()
        assertFalse(cell.capabilities(1L, true))
        assertEquals(0L, cell.generation)
    }

    @Test
    fun validationIsIndependentOfProbeAndSessionCounters() {
        val wifi = MultiPathLink<Long>(1)
        wifi.physical = "unvalidated"
        wifi.available(8L, true)
        val generation = wifi.generation
        assertFalse(wifi.ready)
        wifi.report("ready", 2, 100, 300, 1000)
        wifi.physical = "validated"
        wifi.capabilities(8L, true)
        assertEquals(generation, wifi.generation)
        assertTrue(wifi.ready)
        wifi.report("retry:timeout:1:2", 1, 105, 310, 2000)
        wifi.report("stats", 1, 105, 310, 2500)
        assertEquals(4000L, wifi.retryAt)
        assertFalse(wifi.ready)
        wifi.lost(8L)
        assertEquals(105L, wifi.up)
        assertEquals(310L, wifi.down)
        wifi.available(9L, true)
        wifi.report("ready", 0, 105, 310, 5000)
        assertEquals(1, wifi.reconnects)
        assertEquals("timeout", wifi.error)
        assertEquals(0, wifi.failures)
        assertEquals(0L, wifi.retryAt)
    }
}
