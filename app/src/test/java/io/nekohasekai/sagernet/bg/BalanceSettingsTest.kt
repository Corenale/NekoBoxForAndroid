package io.nekohasekai.sagernet.bg

import org.junit.Assert.*
import org.junit.Test

class BalanceSettingsTest {
    @Test fun migrationAndOverrides() {
        val old = WifiPolicy(balance = BalanceSettings.decode(""))
        assertEquals(Strategy.ROUND_ROBIN, old.effectiveBalance(BalanceSettings()).strategy)
        val global = BalanceSettings(Strategy.ADAPTIVE, Preset.PERFORMANCE, 42, 10, 15)
        assertEquals(global, old.effectiveBalance(global))
        assertEquals(global, BalanceSettings.decode(global.encode()))
        assertNull(BalanceSettings.decode("unknown,mode"))
        val local = old.copy(balance = BalanceSettings(Strategy.WEIGHTED, wifi = 99))
        assertEquals(99, local.effectiveBalance(global).wifi)
        assertEquals(10, local.effectiveBalance(global).interval)
        val latency = old.copy(balance = BalanceSettings(Strategy.ADAPTIVE, Preset.LOW_LATENCY))
        assertEquals(Preset.LOW_LATENCY, latency.effectiveBalance(global).preset)
        for (mode in ChannelMode.entries.drop(1)) {
            assertEquals(Strategy.ROUND_ROBIN, local.copy(mode = mode).effectiveBalance(global).strategy)
        }
    }

    @Test fun strategyChangesDoNotInterruptFailback() {
        val policy = WifiPolicy(mode = ChannelMode.WIFI_PREFERRED)
        val manager = ChannelPolicy()
        assertEquals(1, manager.decide(policy, false, true, 0).prefer)
        assertEquals(1, manager.decide(policy, true, true, 1).prefer)
        val edited = policy.copy(global = BalanceSettings(Strategy.WEIGHTED))
        assertEquals(1, manager.decide(edited, true, true, 5000).prefer)
        assertEquals(0, manager.decide(edited, true, true, 10001).prefer)
    }

    @Test fun sparseUnknownHistory() {
        assertEquals("—", probeText(Double.NaN))
        assertEquals("—", probeText(-1.0))
        val history = ProbeHistory()
        history.sample(0, 1, 0, 1, 0.0)
        assertEquals("", history.encode())
        repeat(3) { history.sample(0,1,1,1,23.0) }
        assertEquals("0,1,23.0", history.encode())
        history.sample(0,2,1,10,23.0)
        assertEquals(2, history.encode().split('|').size)
        repeat(500) { history.sample(1,1,it,it.toLong(),24.0) }
        assertEquals(256, history.encode().split('|').size)
    }
}
