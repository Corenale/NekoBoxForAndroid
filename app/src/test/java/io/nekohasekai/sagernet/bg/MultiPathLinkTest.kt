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
}
