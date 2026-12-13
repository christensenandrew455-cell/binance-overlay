package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class BrtiSingleCsvTest {
    @Test fun writesChronologicalHoursAndResumesAfterPartialTail(){
        val f=File.createTempFile("brti-one",".csv")
        try{
            val first=1790002800L
            val hour=DoubleArray(3600){60000.0+it}
            BrtiSingleCsv.initialize(f,BrtiSingleCsv.scan(f,first,first+7200))
            BrtiSingleCsv.appendHour(f,first,hour,0)
            f.appendText("partial row")
            val prefix=BrtiSingleCsv.scan(f,first,first+7200)
            assertEquals(first+3600,prefix.next)
            assertEquals(3600,prefix.valid)
            BrtiSingleCsv.initialize(f,prefix)
            hour[7]=Double.NaN
            BrtiSingleCsv.appendHour(f,first+3600,hour,0)
            val end=BrtiSingleCsv.scan(f,first,first+7200)
            assertEquals(first+7200,end.next)
            assertEquals(7199,end.valid)
            assertTrue(end.missing)
            assertEquals(f.length(),end.bytes)
            assertEquals(7201,f.useLines{it.count()})
            val restored=DoubleArray(3600){Double.NaN}
            BrtiSingleCsv.Source(f).use{it.loadHour(first+3600,restored,0){}}
            assertEquals(60000.0,restored[0],0.0)
            assertTrue(restored[7].isNaN())
        }finally{f.delete()}
    }
}
