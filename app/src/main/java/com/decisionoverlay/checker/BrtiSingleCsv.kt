package com.decisionoverlay.checker

import java.io.BufferedReader
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant

/** A single chronological CSV, with complete hours as resumable checkpoints. */
internal object BrtiSingleCsv {
    const val HEADER="second_epoch,utc_timestamp,bitcoin_price_usd,status"
    const val HOUR=3600
    data class Prefix(val next:Long,val bytes:Long,val valid:Int,val missing:Boolean)

    private fun price(line:String,second:Long):Double? {
        val fields=line.split(',')
        if(fields.size!=4||fields[0].toLongOrNull()!=second||
            fields[1]!=Instant.ofEpochSecond(second).toString())return null
        return when(fields[3]){
            "OK"->fields[2].toDoubleOrNull()?.takeIf{it.isFinite()&&it>0}
            "MISSING"->if(fields[2].isEmpty())Double.NaN else null
            else->null
        }
    }

    /** Validate and count only complete hours, including their final newline. */
    fun scan(file:File,first:Long,last:Long,check:()->Unit={}):Prefix {
        if(!file.isFile||file.length()==0L)return Prefix(first,0,0,false)
        val length=file.length()
        return file.bufferedReader().use{reader->
            require(reader.readLine()==HEADER){"Invalid BRTI CSV header"}
            var bytes=HEADER.length+1L
            var next=first
            var valid=0
            var missing=false
            while(next<last){
                var hourBytes=0L
                var hourValid=0
                for(i in 0 until HOUR){
                    if(i%1024==0)check()
                    val line=reader.readLine()?:return@use Prefix(next,bytes,valid,missing)
                    val p=price(line,next+i)?:return@use Prefix(next,bytes,valid,missing)
                    hourBytes+=line.length+1L
                    if(p.isFinite())hourValid++
                }
                if(bytes+hourBytes>length)break
                bytes+=hourBytes
                valid+=hourValid
                missing=missing||hourValid<HOUR
                next+=HOUR
            }
            Prefix(next,bytes,valid,missing)
        }
    }

    fun initialize(file:File,prefix:Prefix){
        RandomAccessFile(file,"rw").use{out->
            out.setLength(prefix.bytes)
            if(prefix.bytes==0L)out.write((HEADER+"\n").toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
    }

    /** Only one writer; a failed or interrupted write is trimmed to the last full hour on resume. */
    fun appendHour(file:File,hour:Long,values:DoubleArray,offset:Int){
        val rows=buildString(HOUR*48){
            for(i in 0 until HOUR){
                val sec=hour+i
                val v=values[offset+i]
                val ok=v.isFinite()&&v>0
                append(sec).append(',').append(Instant.ofEpochSecond(sec)).append(',')
                if(ok)append(v)
                append(',').append(if(ok)"OK" else "MISSING").append('\n')
            }
        }.toByteArray(Charsets.UTF_8)
        RandomAccessFile(file,"rw").use{out->
            val start=out.length()
            out.seek(start)
            try{out.write(rows);out.fd.sync()}
            catch(e:Exception){out.setLength(start);throw e}
        }
    }

    /** Sequential source for a repair or an earlier overlapping export. */
    class Source(file:File):java.io.Closeable {
        private val reader:BufferedReader=file.bufferedReader()
        private var pending:String?=null
        init {
            try{require(reader.readLine()==HEADER){"Invalid previous BRTI CSV"};pending=reader.readLine()}
            catch(e:Exception){reader.close();throw e}
        }
        fun loadHour(hour:Long,values:DoubleArray,offset:Int,check:()->Unit){
            while(pending!=null){
                check()
                val line=pending!!
                val second=line.substringBefore(',').toLongOrNull()?:run{pending=null;return}
                if(second>=hour+HOUR)return
                pending=reader.readLine()
                if(second<hour)continue
                val p=price(line,second)?:continue
                val index=offset+(second-hour).toInt()
                if(p.isFinite()&&!values[index].isFinite())values[index]=p
            }
        }
        override fun close(){reader.close()}
    }
}
