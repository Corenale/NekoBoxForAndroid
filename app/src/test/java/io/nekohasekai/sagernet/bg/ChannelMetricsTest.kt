package io.nekohasekai.sagernet.bg

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ChannelMetricsTest {
    @Test fun detailsWiring() {
        // Guard the missing call regression in the Compose sources. This is
        // a source contract, not an Android rendering or screenshot test.
        val ui = File("src/main/java/io/nekohasekai/sagernet/ui/compose")
        val link = File(ui,"MultiPathScreen.kt").readText().substringAfter("fun LinkCard(").substringBefore("fun Distribution(")
        assertEquals(1,Regex("""BalanceDetails\(""").findAll(link).count())
        assertTrue(File(ui,"BalancePanel.kt").readText().substringAfter("fun BalanceDetails(").contains("SmartDetails(policy, q, i, expanded, ready)"))
    }

    @Test fun missingAndDifferentGenerations() {
        assertNull(channelMetrics(JSONObject(),0,1))
        assertNull(channelMetrics(JSONObject("""{"balance":{"Channels":[null]}}"""),0,1))
        val policy = JSONObject("""{"balance":{"Channels":[{"Generation":5,"Count":1},{"Generation":8,"Monitor":{"Counts":[2]}}]}}""")
        assertEquals(1,channelMetrics(policy,0,5)!!.getInt("Count"))
        assertNull(channelMetrics(policy,0,8))
        val m = channelMetrics(policy,1,8)!!.getJSONObject("Monitor")
        assertEquals(1,baselinePhase(m))
        assertEquals(0,baselinePhase(JSONObject()))
        assertEquals(3,baselinePhase(m.put("BaselineExpired",true)))
        assertEquals(4,baselinePhase(JSONObject("""{"Counts":[5]}""")))
        assertEquals(2,baselinePhase(JSONObject("""{"Counts":[3],"State":1}""")))
    }

    @Test fun historySpan() {
        assertEquals(listOf(15,30,60,360,720,1440),historyWindows)
        for (w in historyWindows) {
            assertEquals(8,fittedSpan(w,100,93,true))
            assertEquals(w,fittedSpan(w,100,93,false))
            assertEquals(w,fittedSpan(w,100,null,true))
            assertEquals(2,fittedSpan(w,100,100,true))
        }
    }

    @Test fun ratesAndSettings() {
        val old = BalanceSettings.decode("ADAPTIVE,BALANCED,50,30,10,15,0,true")!!
        assertEquals(0,old.limiter.mode)
        assertTrue(old.limiter.up && !old.limiter.down)
        val rate = RateSettings(mode=1,rates=listOf("0","1.25","0","2","0","0"))
        assertTrue(rate.valid)
        assertEquals(1.25,JSONObject(rate.wire()).getJSONArray("Rates").getDouble(1),0.0)
        val changed = old.copy(limiter=rate)
        assertEquals(changed,BalanceSettings.decode(changed.encode()))
        for (mode in ChannelMode.entries) assertEquals(rate,WifiPolicy(mode=mode).effectiveBalance(changed).limiter)
        for (bad in listOf("NaN","-1","0.00001","Infinity",".","100001"))
            assertFalse(rate.copy(rates=List(6){bad}).valid)
    }
}
