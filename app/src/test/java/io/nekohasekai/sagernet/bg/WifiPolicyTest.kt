package io.nekohasekai.sagernet.bg

import org.junit.Assert.*
import org.junit.Test

class WifiPolicyTest {
    private val wifi = WifiIdentity("Home","ab:11:22:33:44:55")
    private val basic = WifiPolicy(id="1",ssid="Home")
    private val direct = basic.copy(id="2",macs=setOf(wifi.bssid,"ab:11:22:33:44:66"),
        trusted=true,route=WifiRoute.DIRECT)
    @Test fun safeMigrationAndPriority() {
        val rules = listOf(basic,direct)
        assertEquals(WifiPolicy(),matchWifi(emptyList(),wifi))
        assertEquals(direct,matchWifi(rules,wifi))
        assertEquals(direct,matchWifi(rules,wifi.copy(bssid="AB:11:22:33:44:66")))
        assertEquals(basic,matchWifi(rules,wifi.copy(bssid="ab:11:22:33:44:99")))
        assertEquals(WifiPolicy(),matchWifi(rules,wifi.copy(ssid="home")))
        assertEquals(WifiPolicy(),matchWifi(rules,WifiIdentity()))
        assertEquals(WifiPolicy(),matchWifi(rules + direct.copy(id="3"),wifi))
        assertEquals(WifiPolicy(),matchWifi(listOf(direct.copy(macs=emptySet())),wifi.copy(bssid="")))
        assertEquals(WifiPolicy(),matchWifi(listOf(direct.copy(trusted=false)),wifi))
        assertEquals(WifiPolicy(),matchWifi(listOf(direct.copy(id="default")),wifi))
    }

    @Test fun disconnectIsDifferentFromFailedProbe() {
        val only = WifiPolicy(mode = ChannelMode.WIFI_ONLY)
        val engine = ChannelPolicy()
        assertEquals(Plan(true, false), engine.decide(only.forAssociation(true), false, true, 0))
        assertEquals(Plan(false, true), engine.decide(only.forAssociation(false), false, true, 1))
        assertEquals(ChannelMode.WIFI_ONLY, only.copy(blockLoss = true).forAssociation(false).mode)
        assertEquals(only, only.forAssociation(true))
    }

    @Test fun redactedBssidCannotBypassSpecificRule() {
        assertEquals(WifiPolicy(), matchWifi(listOf(basic, direct), wifi.copy(bssid = "02:00:00:00:00:00")))
    }

    @Test fun onlyAndStandby() {
        val engine = ChannelPolicy()
        assertEquals(Plan(true,false),engine.decide(basic.copy(mode=ChannelMode.WIFI_ONLY),false,true,0))
        assertEquals(Plan(false,true),engine.decide(basic.copy(mode=ChannelMode.MOBILE_ONLY),true,false,0))
        val hot = basic.copy(mode=ChannelMode.WIFI_PREFERRED)
        assertEquals(Plan(true,true,0),engine.decide(hot,true,true,0))
        assertEquals(Plan(true,true,1),engine.decide(hot,false,true,10))
        assertEquals(1,engine.decide(hot,true,true,20).prefer)
        assertEquals(1,engine.decide(hot,false,true,100).prefer)
        assertEquals(1,engine.decide(hot,true,true,120).prefer)
        assertEquals(0,engine.decide(hot,true,true,10120).prefer)
        val eco = hot.copy(mode=ChannelMode.MOBILE_PREFERRED,hot=false)
        assertEquals(Plan(false,true,1),engine.decide(eco,true,true,11000))
        assertTrue(engine.decide(eco,false,false,12000).wifi)
    }

    @Test fun profileReferenceAndRevocation() {
        val profile = basic.copy(route=WifiRoute.CUSTOM_PROFILE, profile=42L)
        assertEquals(42L,matchWifi(listOf(profile),wifi).profile)
        assertEquals(WifiRoute.SAME_AS_MOBILE,matchWifi(listOf(profile.copy(enabled=false)),wifi).route)
        val channel = MultiPathLink<Long>(1)
        channel.available(1L,true)
        channel.report("ready",2,55,80,100)
        val old = channel.generation
        channel.rotate()
        assertFalse(channel.ready)
        assertTrue(channel.generation>old)
        assertEquals(80L,channel.down)
    }
}
