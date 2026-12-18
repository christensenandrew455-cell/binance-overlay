package com.decisionoverlay.checker

import java.math.BigDecimal
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class KalshiPatternCatalogTest {
    private val catalog=KalshiPatternCatalog
    private fun q(m:String,t:Instant,b:String,a:String)=KalshiPatternCatalog.Quote(m,t,BigDecimal(b),BigDecimal(a))
    @Test fun exactCoinAllowLists(){
        assertEquals(20,catalog.rules.size)
        assertEquals(78,catalog.rules.filter{!it.mirrored}.sumOf{it.coins.size})
        assertEquals(36,catalog.rules.filter{it.mirrored}.sumOf{it.coins.size})
        val eight=catalog.rules.single{it.id==8&&!it.mirrored}
        assertEquals(setOf("BTC","ETH","XRP","DOGE","BNB","HYPE","NEAR"),eight.coins)
        for(r in catalog.rules.filter{!it.mirrored}){
            val m=catalog.rules.single{it.id==r.id&&it.mirrored}
            assertEquals(100-r.from,m.from);assertEquals(100-r.to,m.to)
            assertNotEquals(r.side,m.side);assertEquals(r.left,m.left)
            assertEquals(r.duration,m.duration);assertEquals(r.hour,m.hour)
            assertEquals(r.width,m.width);assertEquals(r.tp,m.tp)
            assertEquals(r.sl,m.sl);assertEquals(r.trail,m.trail)
        }
    }
    @Test fun mirroredEntryAndTimeChecks(){
        val m="KXBTC15M-TEST"
        val close=Instant.parse("2026-12-02T15:15:00Z")
        val now=close.minusSeconds(540)
        val quotes=mapOf(12 to q(m,close.minusSeconds(720),"29","31"),9 to q(m,now,"49","51"))
        assertTrue(catalog.matches(m,close,now,quotes).any{it.id==1&&it.mirrored&&it.side=="YES"})
        assertTrue(catalog.matches(m,close,now.minusSeconds(1),quotes).isEmpty())
        assertTrue(catalog.matches(m,close,now.plusSeconds(3),quotes).isEmpty())
        assertTrue(catalog.matches(m,close,now,quotes.filterKeys{it!=12}).isEmpty())
        assertTrue(catalog.matches(m,close,now,quotes+(12 to q("KXETH15M-TEST",close.minusSeconds(720),"29","31"))).isEmpty())
        val noCoin="KXDOGE15M-TEST"
        assertFalse(catalog.matches(noCoin,close,now,quotes.mapValues{it.value.copy(market=noCoin)}).any{it.id==1&&it.mirrored})
    }
    @Test fun exactHourAndExcludedCoin(){
        val close=Instant.parse("2026-12-02T10:15:00Z") // 5:15 ET
        val now=close.minusSeconds(780)
        fun has(m:String,c:Instant):Boolean{
            val t=c.minusSeconds(780)
            return catalog.matches(m,c,t,mapOf(14 to q(m,c.minusSeconds(840),"49","51"),13 to q(m,t,"59","61"))).any{it.id==8&&!it.mirrored}
        }
        assertTrue(has("KXBTC15M-TEST",close))
        assertFalse(has("KXSOL15M-TEST",close))
        assertFalse(has("KXZEC15M-TEST",close))
        assertFalse(has("KXBTC15M-TEST",close.plusSeconds(4*3600L)))
    }
    @Test fun noSideInversionAndInvalidSide(){
        val quote=q("KXBTC15M-TEST",Instant.EPOCH,"39","41")
        assertEquals(BigDecimal(39),quote.bid("YES"))
        assertEquals(BigDecimal(41),quote.ask("YES"))
        assertEquals(BigDecimal(59),quote.bid("NO")) // 100 - YES ask
        assertEquals(BigDecimal(61),quote.ask("NO")) // 100 - YES bid
        assertThrows(IllegalArgumentException::class.java){quote.bid("yes")}
        assertThrows(IllegalArgumentException::class.java){quote.ask("")}
    }
    @Test fun exitUsesHeldSideAndPeak(){
        val m="KXBTC15M-TEST";val t=Instant.EPOCH
        val r=catalog.rules.single{it.id==1&&!it.mirrored}
        val p=KalshiPatternCatalog.PaperPosition(r,m,BigDecimal(50))
        assertNull(p.observe(q(m,t,"10","11")))
        assertEquals("take_profit",p.observe(q(m,t.plusSeconds(60),"9","10")))
        val trail=catalog.rules.single{it.id==7&&!it.mirrored}
        val p2=KalshiPatternCatalog.PaperPosition(trail,m,BigDecimal(80))
        assertNull(p2.observe(q(m,t,"4","5")))
        assertEquals("trailing_stop",p2.observe(q(m,t.plusSeconds(60),"19","20")))
        val stop=catalog.rules.single{it.id==10&&!it.mirrored}
        val p3=KalshiPatternCatalog.PaperPosition(stop,m,BigDecimal(90))
        assertEquals("stop_loss",p3.observe(q(m,t,"70","72")))
    }
}
