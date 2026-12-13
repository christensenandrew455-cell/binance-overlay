package com.decisionoverlay.checker

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigDecimal
import java.time.Instant
import java.util.PriorityQueue

/** Merge ordered BRTI exports with bounded open files and memory, regardless of selection order. */
internal object BrtiCsvMerge {
    const val HEADER = "second_epoch,utc_timestamp,bitcoin_price_usd,status"
    private const val FAN_IN = 16
    data class Source(val name: String, val open: () -> InputStream)
    data class Result(val rows: Long, val missing: Long, val gaps: Long, val first: Long, val last: Long)
    private data class Row(val second: Long, val price: BigDecimal?, val line: String)

    private class Cursor(val name: String, val reader: BufferedReader) {
        var row: Row? = null
        private var previous: Long? = null
        fun start() {
            require(reader.readLine()?.removePrefix("\uFEFF") == HEADER) { "$name: not a BRTI CSV" }
            advance()
            require(row != null) { "$name: no data rows" }
        }
        fun advance() {
            val line = reader.readLine()
            if (line == null) { row = null; return }
            val parts = line.split(',')
            require(parts.size == 4) { "$name: invalid CSV row" }
            val sec = parts[0].toLongOrNull() ?: error("$name: invalid timestamp")
            require(previous == null || sec >= previous!!) { "$name: timestamps out of order" }
            require(parts[1] == Instant.ofEpochSecond(sec).toString()) { "$name: inconsistent UTC timestamp" }
            val price = when (parts[3]) {
                "OK" -> parts[2].toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
                    ?: error("$name: invalid price at $sec")
                "MISSING" -> { require(parts[2].isEmpty()) { "$name: invalid missing price" }; null }
                else -> error("$name: invalid status")
            }
            previous = sec
            row = Row(sec, price, line)
        }
    }

    private fun combine(sources: List<Source>, writer: BufferedWriter): Result {
        val cursors = ArrayList<Cursor>()
        val queue = PriorityQueue<Cursor>(compareBy { it.row!!.second })
        try {
            for (source in sources) {
                val cursor = Cursor(source.name, source.open().bufferedReader())
                cursors.add(cursor)
                cursor.start()
                queue.add(cursor)
            }
            writer.write(HEADER); writer.newLine()
            var rows = 0L
            var missing = 0L
            var gaps = 0L
            var first = 0L
            var last = 0L
            while (queue.isNotEmpty()) {
                val second = queue.peek().row!!.second
                var selected: Row? = null
                while (queue.isNotEmpty() && queue.peek().row!!.second == second) {
                    val cursor = queue.remove()
                    val row = cursor.row!!
                    val prior = selected
                    if (prior == null || prior.price == null && row.price != null) selected = row
                    else if (prior.price != null && row.price != null) {
                        require(prior.price.compareTo(row.price) == 0) { "Conflicting BTC prices at ${Instant.ofEpochSecond(second)}" }
                    }
                    cursor.advance()
                    if (cursor.row != null) queue.add(cursor)
                }
                val row = checkNotNull(selected)
                if (rows == 0L) first = second else gaps += second - last - 1
                last = second
                writer.write(row.line); writer.newLine()
                rows++
                if (row.price == null) missing++
            }
            return Result(rows, missing, gaps, first, last)
        } finally {
            for (cursor in cursors) runCatching { cursor.reader.close() }
        }
    }

    /** Uses temporary merge runs when necessary; does not load entire CSVs in memory.
     * The caller owns output and must discard it on failure. No artificial input size/count cap. */
    fun merge(sources: List<Source>, scratch: File, output: OutputStream,
              progress: (String) -> Unit = {}): Result {
        require(sources.isNotEmpty()) { "No BRTI CSV files selected" }
        require(scratch.isDirectory || scratch.mkdirs()) { "Cannot create merge cache" }
        val workspace = File.createTempFile("brti-merge-", ".tmp", scratch)
        check(workspace.delete() && workspace.mkdir()) { "Cannot create merge workspace" }
        try {
            var runs = sources.map { it to null as File? }
            var pass = 0
            while (runs.size > FAN_IN) {
                val next = ArrayList<Pair<Source, File?>>()
                for ((index, group) in runs.chunked(FAN_IN).withIndex()) {
                    if (group.size == 1) { next.add(group[0]); continue }
                    progress("Merging files: pass ${pass + 1}, batch ${index + 1}")
                    val file = File(workspace, "$pass-$index.csv")
                    file.bufferedWriter().use { combine(group.map { it.first }, it) }
                    next.add(Source(file.name) { file.inputStream() } to file)
                    group.forEach { it.second?.delete() }
                }
                runs = next
                pass++
            }
            progress("Writing combined CSV")
            val writer = output.bufferedWriter()
            val result = combine(runs.map { it.first }, writer)
            writer.flush()
            return result
        } finally {
            workspace.deleteRecursively()
        }
    }
}
