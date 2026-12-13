package com.decisionoverlay.checker

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.Instant

class BrtiCsvMergeTest {
    private fun source(name:String,vararg rows:Pair<Long,String>):BrtiCsvMerge.Source {
        val csv=BrtiCsvMerge.HEADER+"\n"+rows.joinToString("\n"){(second,price)->
            "$second,${Instant.ofEpochSecond(second)},$price,${if(price.isEmpty())"MISSING" else "OK"}"
        }+"\n"
        return BrtiCsvMerge.Source(name){csv.byteInputStream()}
    }
    @Test fun hundredFilesSelectedInReverseOrder(){
        val dir=Files.createTempDirectory("brti-test").toFile()
        try{
            val start=1790000000L
            val inputs=(0 until 100).reversed().map{i->source("day-$i.csv",(start+i) to "90000")}
            val output=ByteArrayOutputStream()
            val result=BrtiCsvMerge.merge(inputs,dir,output)
            assertEquals(100L,result.rows)
            assertEquals(start,result.first)
            assertEquals(start+99,result.last)
            assertEquals(0L,result.gaps)
            val lines=output.toString("UTF-8").trim().lines()
            assertEquals(101,lines.size)
            assertEquals(BrtiCsvMerge.HEADER,lines.first())
            assertEquals((0 until 100).map{start+it},lines.drop(1).map{it.substringBefore(',').toLong()})
            assertTrue(dir.listFiles()!!.isEmpty())
        }finally{dir.deleteRecursively()}
    }
    @Test fun overlappingFilesPreferKnownPriceAndReportGaps(){
        val dir=Files.createTempDirectory("brti-test").toFile()
        try{
            val result=BrtiCsvMerge.merge(listOf(source("b",3L to "10.0",5L to ""),source("a",1L to "8",3L to "10"),source("c",3L to "")),dir,ByteArrayOutputStream())
            assertEquals(3L,result.rows)
            assertEquals(2L,result.gaps)
            assertEquals(1L,result.missing)
        }finally{dir.deleteRecursively()}
    }
    @Test fun rejectsConflictingPrices(){
        val dir=Files.createTempDirectory("brti-test").toFile()
        try{
            try{
                BrtiCsvMerge.merge(listOf(source("a",1L to "8"),source("b",1L to "9")),dir,ByteArrayOutputStream())
                fail("Conflicting prices must fail")
            }catch(e:IllegalArgumentException){assertTrue(e.message!!.contains("Conflicting"))}
        }finally{dir.deleteRecursively()}
    }
}
