package com.decisionoverlay.checker
import java.math.BigDecimal
import org.junit.Assert.*
import org.junit.Test
class KalshiLivePriceTraceTest {
    @Test fun csvPreservesPreciseFieldsAndEscapesDetails(){
        assertEquals("QUOTE,1,20.01,,\"a,b\",\"a\"\"b\"",KalshiLivePriceTrace.csv("QUOTE",1,BigDecimal("20.01"),null,"a,b","a\"b"))
        assertEquals("0.1",KalshiLivePriceTrace.price(BigDecimal("0.10")))
        assertNull(KalshiLivePriceTrace.price(BigDecimal("100")))
        assertNull(KalshiLivePriceTrace.price(BigDecimal.ZERO))
    }
    @Test fun exportCopiesExistingCompletePrefix(){
        val dir=kotlin.io.path.createTempDirectory().toFile()
        try{
            val file=java.io.File(dir,"Kalshi-live-123.csv")
            file.writeText("header\nrow\n")
            val out=java.io.ByteArrayOutputStream()
            KalshiLivePriceTrace.copySnapshot(file,out)
            assertEquals("header\nrow\n",out.toString("UTF-8"))
            assertEquals(file,KalshiLivePriceTrace.latest(dir))
        }finally{dir.deleteRecursively()}
    }
}
