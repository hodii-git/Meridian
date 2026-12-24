package com.meridian.core

import java.io.*
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Keeps downloaded history on disk in fixed calendar blocks, so tests over overlapping dates reuse it.
 * Only blocks that are fully in the past are saved; the block still forming is downloaded each time.
 */
class CandleCache(private val dir: File) {
    private val day = 86_400_000L

    fun candles(symbol: String, interval: String, start: Long, end: Long, fetch: (Long, Long) -> List<Candle>): List<Candle> {
        val span = day * when (interval) { "1m" -> 1; "2h" -> 40; else -> 400 }
        return blocks("$interval/$symbol", span, start, end, fetch, { c ->
            writeLong(c.openTime); writeDouble(c.open); writeDouble(c.high); writeDouble(c.low); writeDouble(c.close)
            writeLong(c.closeTime); writeDouble(c.quoteVolume); writeDouble(c.trades); writeDouble(c.takerBuy)
        }, { Candle(readLong(), readDouble(), readDouble(), readDouble(), readDouble(), readLong(), readDouble(), readDouble(), readDouble()) }, { it.openTime })
    }

    fun funding(symbol: String, start: Long, end: Long, fetch: (Long, Long) -> List<Pair<Long, Double>>) =
        blocks("funding/$symbol", 30 * day, start, end, fetch, { writeLong(it.first); writeDouble(it.second) }, { readLong() to readDouble() }, { it.first })

    private fun <T> blocks(path: String, span: Long, start: Long, end: Long, fetch: (Long, Long) -> List<T>,
        save: DataOutputStream.(T) -> Unit, load: DataInputStream.() -> T, time: (T) -> Long): List<T> {
        val out = ArrayList<T>()
        for (n in start / span..end / span) {
            val from = n * span
            val to = from + span - 1
            val file = File(dir, "$path/$n.gz")
            var rows = if (file.exists()) runCatching {
                DataInputStream(GZIPInputStream(file.inputStream().buffered())).use { i -> List(i.readInt()) { i.load() } }
            }.getOrNull() else null
            if (rows == null) {
                rows = fetch(from, to)
                // A day's margin, so a candle is never saved before it is final
                if (to < System.currentTimeMillis() - day) runCatching {
                    file.parentFile?.mkdirs()
                    val tmp = File(file.path + ".tmp")
                    DataOutputStream(GZIPOutputStream(tmp.outputStream().buffered())).use { o -> o.writeInt(rows.size); rows.forEach { o.save(it) } }
                    tmp.renameTo(file)
                }
            }
            rows.filterTo(out) { time(it) in start..end }
        }
        return out
    }
}
