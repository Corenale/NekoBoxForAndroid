package io.nekohasekai.sagernet.bg

import java.io.File
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class MultiPathMetricsTest {
    @Test fun unitsAndShares() {
        val units = listOf("Кбит/с","Мбит/с","Гбит/с")
        assertTrue(mpMeasure(999.0, units, 1000).endsWith(" Кбит/с"))
        assertTrue(mpMeasure(83700.0, units, 1000).endsWith(" Мбит/с"))
        assertTrue(mpMeasure(1e6, units, 1000).endsWith(" Гбит/с"))
        assertEquals("%.2f МБ".format(Locale.getDefault(), 1.5), mpMeasure(1572864.0, listOf("Б","КБ","МБ"),1024))
        assertEquals(0.0, mpShare(0,0),0.0)
        assertEquals(25.0,mpShare(1,4),0.0)
    }

    @Test fun combinedRatesAndBoundedHistory() {
        val m = MultiPathMetrics(0)
        repeat(950) {
            val n = (it + 1L)*1000
            m.sample(n,listOf(n,n*2,n*3,n*4))
        }
        assertEquals(900,m.history.size)
        assertEquals(51000L,m.history.first().time)
        assertEquals(32.0,m.history.last().total(0),0.0)
        assertEquals(48.0,m.peaks[1],0.0)
    }

    @Test fun resetDoesNotInterruptOtherChannel() {
        val m = MultiPathMetrics(0)
        val current = listOf(20L,40L,50L,60L)
        m.transition(0,100,true,false)
        m.transition(1,150,true,false)
        m.transition(0,900,false,true)
        m.sample(1000,current)
        assertEquals(800L,m.uptime(0,1000))
        assertEquals(850L,m.uptime(1,1000))
        assertEquals(1,m.failures[0])
        m.reset(1100,current)
        assertTrue(m.history.isEmpty())
        assertEquals(0L,m.bytes(0,20))
        assertEquals(0,m.failures[0])
        assertEquals(1000L,m.uptime(1,2100))
        m.sample(2100,current)
        assertEquals(0.0,m.history.last().total(1),0.0)
    }

    @Test fun unvalidatedWifiAndReplacement() {
        val wifi = MultiPathLink<Long>(1)
        wifi.physical = "unvalidated"
        wifi.available(2L,true)
        wifi.report("ready",1,20,30,1000)
        assertTrue(wifi.ready)
        val old = wifi.generation
        wifi.available(3L,true)
        assertFalse(wifi.ready)
        assertTrue(wifi.generation > old)
        assertEquals(30L,wifi.down)
    }

    @Test fun longRussianLabelsUseWrappingText() {
        val strings = File("src/main/res/values-ru/multipath.xml").readText()
        assertTrue(strings.contains("После изменения режима"))
        val screen = File("src/main/java/io/nekohasekai/sagernet/ui/compose/MultiPathScreen.kt").readText()
        assertTrue(screen.contains("FlowRow"))
        assertFalse(screen.contains("maxLines = 1"))
    }
}
