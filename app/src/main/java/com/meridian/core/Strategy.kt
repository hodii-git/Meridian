package com.meridian.core

import kotlin.math.sqrt

const val DAY = 86_400_000L

/**
 * One finished UTC day of one coin. funding is the sum of that day's funding rates.
 * buyers is the share of traded value that came from aggressive buyers, 0 to 1.
 */
data class DayBar(val close: Double, val quoteVolume: Double, val funding: Double = 0.0, val buyers: Double = Double.NaN)

/**
 * Port of meridian_momentum_backtest.py: the average of five long/short sleeves.
 * data maps symbol -> (day number -> bar). Weights are fractions of equity, negative is short.
 */
object Strategy {
    const val HISTORY = 75
    /** A coin opens only if its confidence score (0-100) is above this. There is no limit on positions. */
    const val MIN_CONFIDENCE = 65
    /** Higher scores get more of the money. */
    private const val TILT = 1.25
    private const val MAX_WEIGHT = 0.15
    /** Days of funding the weights read, counting the days used to measure recent swings. */
    const val FUNDING_DAYS = 50
    private const val SWING_DAYS = 10
    /** Yearly swing the book is allowed before it is made smaller. */
    private const val MAX_SWING = 0.30
    private const val COST = 0.001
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

    /**
     * The five sleeves, made smaller when their own last 10 days swung hard. Never made bigger.
     * Only confident coins are kept (see confident), and confidence is filled with their 0-100 scores.
     * memo keeps finished days so a backtest does not work them out again.
     */
    fun weights(data: Map<String, Map<Long, DayBar>>, day: Long, memo: MutableMap<Long, Map<String, Double>> = HashMap(),
                confidence: MutableMap<String, Int> = HashMap()): Map<String, Double> {
        fun at(d: Long) = memo.getOrPut(d) { confident(sleeves(data, d)) }
        val returns = (day - SWING_DAYS until day).map { d ->
            val now = at(d)
            val before = at(d - 1)
            val gain = now.entries.sumOf { (s, w) ->
                val a = data[s]?.get(d)?.close
                val b = data[s]?.get(d + 1)
                if (a == null || b == null) 0.0 else w * (b.close / a - 1 - b.funding)
            }
            val turnover = (now.keys + before.keys).sumOf { kotlin.math.abs((now[it] ?: 0.0) - (before[it] ?: 0.0)) }
            gain - turnover * COST
        }
        val mean = returns.average()
        val swing = sqrt(returns.sumOf { (it - mean) * (it - mean) } / (returns.size - 1) * 365)
        val size = if (swing > MAX_SWING) MAX_SWING / swing else 1.0
        val all = scores(sleeves(data, day))
        at(day).keys.forEach { confidence[it] = all.getValue(it).toInt() }
        return at(day).mapValues { it.value * size }
    }

    /**
     * Confidence score, 0-100: where the size of a coin's combined weight, long or short, ranks among
     * all coins with a weight that day. Ties share a rank. It is not a chance of winning.
     */
    fun scores(weights: Map<String, Double>): Map<String, Double> {
        val sorted = weights.values.map { kotlin.math.abs(it) }.sorted()
        return weights.mapValues { (_, w) ->
            val v = kotlin.math.abs(w)
            (sorted.binarySearchFirst(v) + sorted.binarySearchFirst(Math.nextUp(v)) + 1) * 50.0 / sorted.size
        }
    }

    /** Index of the first value not below v. */
    private fun List<Double>.binarySearchFirst(v: Double): Int {
        var lo = 0
        var hi = size
        while (lo < hi) { val mid = (lo + hi) / 2; if (this[mid] < v) lo = mid + 1 else hi = mid }
        return lo
    }

    /**
     * Keeps coins scoring above MIN_CONFIDENCE and shares the whole book's money among them,
     * more to higher conviction. No coin gets more than MAX_WEIGHT of equity.
     */
    fun confident(weights: Map<String, Double>): Map<String, Double> {
        val score = scores(weights)
        val kept = weights.filterKeys { score.getValue(it) > MIN_CONFIDENCE }
            .mapValues { (_, w) -> Math.copySign(Math.pow(kotlin.math.abs(w), TILT), w) }
        val scale = weights.values.sumOf { kotlin.math.abs(it) } / kept.values.sumOf { kotlin.math.abs(it) }
        return kept.mapValues { (_, w) -> (w * scale).coerceIn(-MAX_WEIGHT, MAX_WEIGHT) }
    }

    private fun buyers(bars: Map<Long, DayBar>, day: Long, lookback: Int): Double? {
        val v = (day - lookback + 1..day).mapNotNull { bars[it]?.buyers?.takeIf { b -> !b.isNaN() } }
        return if (v.isEmpty()) null else v.average()
    }

    /** The average of the seven sleeves at full size. */
    fun sleeves(data: Map<String, Map<Long, DayBar>>, day: Long): Map<String, Double> {
        val total = HashMap<String, Double>()
        fun add(w: Map<String, Double>, scale: Double) = w.forEach { (s, v) -> total.merge(s, v * scale, Double::plus) }
        // Six sleeves, each smoothed over the last 7 days
        for (d in day - 6..day) {
            val top = universe(data, d, 30)
            for (lookback in listOf(7, 14, 30))
                add(longShort(top.mapNotNull { s -> momentum(data.getValue(s), d, lookback)?.let { s to it } }.toMap()), 1.0 / 49)
            add(longShort(top.associateWith { carry(data.getValue(it), d, 30) }), 1.0 / 49)
            // Buyer pressure on the top 30 and top 120: buy where buyers push hardest, short where sellers do
            for (group in listOf(top, universe(data, d, 120)))
                for (lookback in listOf(7, 14, 30))
                    add(longShort(group.mapNotNull { s -> buyers(data.getValue(s), d, lookback)?.let { s to it } }.toMap()), 1.0 / 147)
        }
        // Funding sleeve on the top 120, rebalanced daily
        add(longShort(universe(data, day, 120).associateWith { carry(data.getValue(it), day, 7) }), 1.0 / 7)
        return total.filterValues { kotlin.math.abs(it) > 1e-9 }
    }

    /** Coins whose funding history the weights depend on. */
    fun fundingNeeded(data: Map<String, Map<Long, DayBar>>, day: Long): Set<String> =
        ((day - SWING_DAYS - 7..day).flatMap { universe(data, it, 30) } + (day - SWING_DAYS - 7..day).flatMap { universe(data, it, 120) }).toSet()
}
