package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.utils.DiagnosticExport
import org.junit.Assert.*
import org.junit.Test

class MultiPathRecoveryTest {
    @Test fun delayedAssociationCannotAuthorizeMobile() {
        val rules = listOf(WifiPolicy(id = "home", ssid = "home", mode = ChannelMode.WIFI_ONLY, blockLoss = true))
        val wifi = WifiIdentity("home")
        assertTrue(policyPending(false, true, false, WifiIdentity(), rules))
        assertTrue(policyPending(true, true, false, wifi, rules))
        assertTrue(policyPending(true, true, true, WifiIdentity(), rules))
        assertFalse(policyPending(true, true, true, wifi, rules))
        val rule = matchWifi(rules, wifi)
        assertFalse(ChannelPolicy().decide(rule.forAssociation(false), false, true, 0).mobile)
        assertFalse(policyPending(false, false, false, WifiIdentity(), emptyList()))
    }

    @Test fun lifecycleAndCounters() {
        val events = mutableListOf<String>()
        val m = MultiPathRecovery(1000) { events.add(it) }
        val both = Plan(true, true)
        assertEquals("starting", m.state(0, both, false, 3))
        m.resolved(1040)
        repeat(3) { m.update(1050, false, false, both, "256,0,0,0,2,256") }
        assertEquals("checking", m.state(0, both, false, 3))
        assertEquals(1, events.count { it == "limit" })
        assertEquals(1, events.count { it == "waiting" })
        m.update(1500, true, false, both, "0,256,0,0,2,256")
        assertEquals("degraded", m.state(1, both, false, 3))
        assertEquals("connected", m.state(1, Plan(true, false), false, 3))
        m.update(1700, true, true, both, "0,256,0,0,2,256")
        m.update(1800, false, false, both, "0,256,0,0,2,256")
        assertEquals("recovering", m.state(0, both, false, 3))
        m.update(4800, false, false, both, "0,256,0,1,2,256")
        assertEquals("unavailable", m.state(0, both, false, 3))
        assertEquals("blocked", m.state(0, both, true, 3))
        m.update(5000, false, true, both, "0,256,0,1,2,256")
        assertEquals("40,500,700,500,700,3200,0,256,0,1,2", m.values())
    }

    @Test fun validationIsIndependent() {
        val link = MultiPathLink<Int>(1)
        link.physical = "unvalidated"
        link.available(42, true)
        link.report("ready", 0, 0, 0, 1)
        assertTrue(link.ready)
        assertEquals("unvalidated", link.physical)
    }

    @Test fun endpointFailureReleasesEconomyReserve() {
        val wifi = MultiPathLink<Int>(1)
        wifi.available(1, true)
        wifi.report("ready", 0, 0, 0, 5)
        val rule = WifiPolicy(mode = ChannelMode.WIFI_PREFERRED, hot = false)
        val engine = ChannelPolicy()
        assertFalse(engine.decide(rule, wifi.ready, false, 5).mobile)
        wifi.report("checking", 0, 0, 0, 10)
        assertTrue(wifi.ready) // routine periodic probe
        wifi.report("withdrawn", 0, 0, 0, 11)
        assertFalse(wifi.ready)
        assertTrue(engine.decide(rule, wifi.ready, false, 11).mobile)
    }

    @Test fun exportsOnlyKnownCategories() {
        val lines = sequenceOf("mixedPassword=secret", "clashApiSecret: secret", "UUID: 1234",
            "ERROR https://user:password@example.org/?token=abc", "PRIVATE KEY", "secret continuation",
            "no validated VPN channel user=42")
        assertEquals("7 lines [REDACTED]\nno validated VPN channel: 1\nerror: 1\n", DiagnosticExport.summarize(lines))
        assertTrue(DiagnosticExport.settings(true, 5, 3).endsWith("[REDACTED]"))
    }
}
