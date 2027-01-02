package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.utils.DiagnosticExport
import org.junit.Assert.*
import org.junit.Test

class NetworkHistoryTest {
    private val reading = Reading(0,0,true,0,35,null,1L to 0,null,null)

    @Test fun migrationAndRedaction() {
        val old = BalanceSettings.decode("ADAPTIVE,BALANCED,50,30,10")!!
        assertEquals(15,old.flags)
        assertTrue(old.history)
        val custom = old.copy(flags=0,preference=2,history=false)
        assertEquals(custom,BalanceSettings.decode(custom.encode()))
        assertEquals("",DiagnosticExport.monitoring("SSID,uuid,mixedPassword"))
        val valid = List(20) { it }.joinToString(",")
        assertTrue(DiagnosticExport.monitoring(valid).contains(valid))
        assertEquals("",DiagnosticExport.monitoring(valid+"\nsecret"))
    }

    @Test fun threeDaysBounded() {
        val h = NetworkHistory()
        val duration = 72*3600
        for (i in 0..duration) h.sample(i*1000L,reading.copy(down=i*10000L,congested=i%2==0))
        val rows = h.encode(duration*1000L-1,24).split('|')
        assertEquals(1440,rows.size)
        val last = rows.last().split(',').map(String::toLong)
        assertEquals(600000L,last[1])
        assertEquals(30000L,last[5])
        assertEquals(0L,last[11])
        assertEquals(35L,last[7]/last[8])
        assertEquals(129600000L,h.congestionMillis)
        h.clear()
        assertEquals("",h.encode(duration*1000L,24))
        assertEquals(0L,h.congestionMillis)
    }

    @Test fun splitMinutesAndMissingData() {
        val h = NetworkHistory()
        h.sample(59500,reading)
        h.sample(60500,reading.copy(up=111,ready=false,weight=null))
        h.sample(62000,reading.copy(up=111,ready=false,weight=null))
        val rows = h.encode(62000,1).split('|').map { it.split(',').map(String::toLong) }
        assertEquals(111L,rows.sumOf { it[2] })
        assertEquals(500L,rows.last()[4])
        assertEquals(500L,rows.last()[8])
        assertEquals(0L,rows.last()[6])
        assertEquals(-1L,rows.last()[10])
        h.sample(600000,reading)
        assertEquals(2,h.encode(600000,1).split('|').size)
    }
}
