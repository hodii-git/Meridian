package com.meridian.core

import kotlin.math.sqrt

const val DAY = 86_400_000L

/** One finished UTC day of one coin. funding is the sum of that day's funding rates. */
data class DayBar(val close: Double, val quoteVolume: Double, val funding: Double = 0.0)

/**
 * Port of meridian_momentum_backtest.py: the average of five long/short sleeves.
 * data maps symbol -> (day number -> bar). Weights are fractions of equity, negative is short.
 */
object Strategy {
    const val HISTORY = 75
    private val EXCLUDED = setOf("USDCUSDT", "BUSDUSDT", "BTCDOMUSDT", "TUSDUSDT", "FDUSDUSDT")

    fun tradable(symbol: String) = symbol.endsWith("USDT") && symbol !in EXCLUDED

    /** The n most traded coins with at least 30 days of history, by 30 day average volume. */
    fun universe(data: Map<String, Map<Long, DayBar>>, day: Long, n: Int): List<String> =
        data.entries.mapNotNull { (s, bars) ->
            if (!tradable(s) || day !in bars || bars.keys.count { it <= day } < 30) return@mapNotNull null
            val volumes = (day - 29..day).mapNotNull { bars[it]?.quoteVolume }
            if (volumes.size < 20) null else s to volumes.average()
        }.sortedByDescending { it.second }.take(n).map { it.first }

    private fun momentum(bars: Map<Long, DayBar>, day: Long, lookback: Int): Double? {
        val now = bars[day]?.close ?: return null
        val then = bars[day - lookback]?.close ?: return null
        val returns = (day - 29..day).map { d ->
            val a = bars[d - 1]?.close ?: return null
            val b = bars[d]?.close ?: return null
            b / a - 1
        }
        val mean = returns.average()
        val sd = sqrt(returns.sumOf { (it - mean) * (it - mean) } / (returns.size - 1))
        return if (sd > 0) (now / then - 1) / sd else null
    }

    private fun carry(bars: Map<Long, DayBar>, day: Long, lookback: Int): Double =
        -(day - lookback + 1..day).sumOf { bars[it]?.funding ?: 0.0 } / lookback

    /** Long the top fifth, short the bottom fifth, half of equity on each side. Ties share a rank. */
    private fun longShort(scores: Map<String, Double>): Map<String, Double> {
        val sorted = scores.values.sorted()
        val rank = scores.mapValues { (_, v) -> (sorted.indexOfFirst { it == v } + sorted.indexOfLast { it == v } + 2) / 2.0 / sorted.size }
        val low = rank.filterValues { it <= 0.2 }.keys
        val high = rank.filterValues { it > 0.8 }.keys
        return high.associateWith { 0.5 / high.size } + low.associateWith { -0.5 / low.size }
    }

    fun weights(data: Map<String, Map<Long, DayBar>>, day: Long): Map<String, Double> {
        val total = HashMap<String, Double>()
        fun add(w: Map<String, Double>, scale: Double) = w.forEach { (s, v) -> total.merge(s, v * scale, Double::plus) }
        // Four sleeves on the top 30, each smoothed over the last 7 days
        for (d in day - 6..day) {
            val top = universe(data, d, 30)
            for (lookback in listOf(7, 14, 30))
                add(longShort(top.mapNotNull { s -> momentum(data.getValue(s), d, lookback)?.let { s to it } }.toMap()), 1.0 / 35)
            add(longShort(top.associateWith { carry(data.getValue(it), d, 30) }), 1.0 / 35)
        }
        // Funding sleeve on the top 120, rebalanced daily
        add(longShort(universe(data, day, 120).associateWith { carry(data.getValue(it), day, 7) }), 1.0 / 5)
        return total.filterValues { kotlin.math.abs(it) > 1e-9 }
    }

    /** Coins whose funding history the weights depend on. */
    fun fundingNeeded(data: Map<String, Map<Long, DayBar>>, day: Long): Set<String> =
        ((day - 6..day).flatMap { universe(data, it, 30) } + universe(data, day, 120)).toSet()
}
