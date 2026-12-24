package com.meridian.core

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

const val BAR = 2 * 3_600_000L
const val MARKET = "BTCUSDT"

/** Boosted trees exported from research/export.py. Predicts the return of a short taken now. */
class Model(text: String) {
    private class Node(val feature: Int, val value: Double, val left: Int, val right: Int, val missingLeft: Boolean)
    private val root = Json.parse(text).obj()
    val features = root["features"].arr().map { it as String }
    val threshold = root["threshold"].num()
    private val base = root["base"].num()
    private val trees = root["trees"].arr().map { t ->
        t.arr().map { n -> val a = n.arr().map { it.num() }
            if (a[0] < 0) Node(-1, a[1], 0, 0, false) else Node(a[0].toInt(), a[1], a[2].toInt(), a[3].toInt(), a[4] == 1.0) }
    }

    fun predict(x: Map<String, Double>): Double {
        val v = DoubleArray(features.size) { x[features[it]] ?: Double.NaN }
        var sum = base
        for (tree in trees) {
            var n = tree[0]
            while (n.feature >= 0) {
                val f = v[n.feature]
                n = tree[if (if (f.isNaN()) n.missingLeft else f <= n.value) n.left else n.right]
            }
            sum += n.value
        }
        return sum
    }
}

data class Signal(val symbol: String, val change24h: Double, val score: Double, val rank: Int)

/** Mirrors research/prep.py and research/events.py. Uses closed 2 hour candles only. */
object Exhaustion {
    const val BARS = 99
    const val BTC_BARS = 2400
    private const val MIN_VOLUME = 5_000_000.0
    private const val DATA_START = 1_577_836_800_000L // 2020-01-01, where the research data begins

    private fun mean(v: List<Double>, need: Int): Double {
        val ok = v.filter { !it.isNaN() && !it.isInfinite() }
        return if (ok.size < need) Double.NaN else ok.average()
    }

    /** Features that depend on one coin alone. Null when there is not enough history. */
    fun coin(c: List<Candle>, listed: Long): Map<String, Double>? {
        val i = c.lastIndex
        if (i < 12) return null
        val last = c[i]
        fun change(n: Int) = if (i >= n) last.close / c[i - n].close - 1 else Double.NaN
        val day = c.subList(i - 11, i + 1)
        val week = c.subList(max(0, i - 83), i + 1)
        val qv24 = day.sumOf { it.quoteVolume }
        var high = 0
        for (k in day.indices) if (day[k].high > day[high].high) high = k
        fun buyers(k: Candle) = if (k.quoteVolume == 0.0) Double.NaN else k.takerBuy / k.quoteVolume
        fun range(k: Candle) = if (k.high == k.low) Double.NaN else k.high - k.low
        fun wick(k: Candle) = (k.high - max(k.open, k.close)) / range(k)
        val weekVolume = week.sumOf { it.quoteVolume }
        val weekTrades = week.sumOf { it.trades }
        val enough = week.size >= 40
        return mapOf(
            "r24" to change(12), "r2" to change(1), "r6" to change(3), "r72" to change(36), "r7d" to change(84),
            "off_high" to last.close / day[high].high - 1,
            "since_high" to (11 - high).toDouble(),
            "vol_fade" to (last.quoteVolume + c[i - 1].quoteVolume) / 2 / day.maxOf { it.quoteVolume },
            "vol_vs_week" to if (enough) qv24 / (weekVolume / week.size * 12) else Double.NaN,
            "buyers" to buyers(last),
            "buyers_chg" to buyers(last) - mean(day.map(::buyers), 10),
            "wick" to wick(last),
            "wick6" to mean(c.subList(i - 2, i + 1).map(::wick), 3),
            "range24" to mean(day.map { range(it) / it.close }, 10),
            "trade_size" to if (enough && last.trades > 0) (last.quoteVolume / last.trades) / (weekVolume / weekTrades) else Double.NaN,
            "age_days" to (last.openTime - max(listed, DATA_START)) / 86_400_000.0,
            "qv24" to qv24, "qv" to ln(qv24))
    }

    /** Top 10 gainers (up more than 10%) that the model rates as tired enough to short, best first. */
    fun scan(model: Model, data: Map<String, List<Candle>>, btc: List<Candle>, listed: Map<String, Long>): List<Signal> {
        require(btc.size >= 1200) { "Not enough Bitcoin history" }
        val time = btc.last().openTime
        // A coin whose latest closed candle is not this one is stale and is left out
        val coins = data.filterValues { it.isNotEmpty() && it.last().openTime == time }
            .mapNotNull { (s, c) -> coin(c, listed[s] ?: DATA_START)?.let { s to it } }.toMap()
        val liquid = coins.filterValues { it.getValue("qv24") > MIN_VOLUME }
        if (liquid.isEmpty()) return emptyList()
        val breadth = liquid.values.count { it.getValue("r24") > 0 }.toDouble() / liquid.size
        val btcChange = btc.last().close / btc[btc.lastIndex - 12].close - 1
        val btcTrend = btc.last().close / btc.takeLast(min(btc.size, BTC_BARS)).map { it.close }.average() - 1
        return liquid.entries.sortedByDescending { it.value.getValue("r24") }.take(10)
            .mapIndexedNotNull { n, (symbol, f) ->
                if (f.getValue("r24") <= 0.10) return@mapIndexedNotNull null
                val score = model.predict(f + mapOf("rank" to n + 1.0, "breadth" to breadth, "btc_r24" to btcChange, "btc_trend" to btcTrend))
                if (score >= model.threshold && score > 0) Signal(symbol, f.getValue("r24"), score, n + 1) else null
            }.sortedByDescending { it.score }
    }
}
