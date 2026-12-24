package com.meridian.core

import kotlin.math.abs

interface History {
    fun universe(): Set<String>
    /** Daily candles opening in [start, end]. */
    fun daily(symbol: String, start: Long, end: Long): List<Candle>
    fun funding(symbol: String, start: Long, end: Long): List<Pair<Long, Double>>
}

data class Progress(val time: Long, val equity: Double, val open: Int, val drawdown: Double, val halted: Boolean)

/**
 * Daily replay of Strategy.weights, accounted like meridian_momentum_backtest.py: decided on the close of day d,
 * held from the open of d+1 to the open of d+2, paying funding of d+1 and a cost on turnover.
 * Unlike the script it applies the bot's position scale and drawdown halt.
 */
class Backtest(
    private val history: History, private val risk: Risk, private val balance: Double,
    private val cancelled: () -> Boolean, private val report: (Progress) -> Unit,
    private val loading: (Int, String) -> Unit, private val cost: Double = 0.001,
) {
    fun run(fromDay: Long, toDay: Long) {
        val first = fromDay - Strategy.HISTORY
        val symbols = history.universe().filter(Strategy::tradable)
        val bars = HashMap<String, Map<Long, DayBar>>()
        val opens = HashMap<String, Map<Long, Double>>()
        symbols.forEachIndexed { n, s ->
            check(!cancelled()) { "Stopped" }
            loading(n * 40 / symbols.size, "Prices: $s")
            val c = history.daily(s, first * DAY, (toDay + 3) * DAY - 1)
            if (c.isNotEmpty()) {
                bars[s] = c.associate { it.openTime / DAY to DayBar(it.close, it.quoteVolume) }
                opens[s] = c.associate { it.openTime / DAY to it.open }
            }
        }

        // The same HISTORY day window the live bot loads
        val window = HashMap<String, HashMap<Long, DayBar>>()
        fun roll(day: Long) {
            for ((s, all) in bars) {
                all[day]?.let { window.getOrPut(s) { HashMap() }[day] = it }
                window[s]?.let { it.remove(day - Strategy.HISTORY + 1); if (it.isEmpty()) window.remove(s) }
            }
        }
        for (d in first until fromDay) roll(d)

        // Funding only for coins the weights will read
        val needed = HashSet<String>()
        for (d in fromDay - 6..toDay) {
            check(!cancelled()) { "Stopped" }
            if (d >= fromDay) roll(d)
            needed += Strategy.universe(window, d, 30)
            if (d >= fromDay) needed += Strategy.universe(window, d, 120)
        }
        needed.forEachIndexed { n, s ->
            check(!cancelled()) { "Stopped" }
            loading(40 + n * 60 / needed.size, "Funding: $s")
            val f = history.funding(s, (fromDay - 40) * DAY, (toDay + 2) * DAY - 1)
                .groupBy { it.first / DAY }.mapValues { d -> d.value.sumOf { it.second } }
            bars[s] = bars.getValue(s).mapValues { (d, b) -> b.copy(funding = f[d] ?: 0.0) }
        }
        loading(100, "Testing")

        window.clear()
        for (d in first until fromDay) roll(d)
        var equity = balance
        var peak = balance
        var drawdown = 0.0
        var held = emptyMap<String, Double>()
        for (d in fromDay..toDay) {
            check(!cancelled()) { "Stopped" }
            roll(d)
            val w = Strategy.weights(window, d).mapValues { it.value * risk.scale }
            var r = -(w.keys + held.keys).sumOf { abs((w[it] ?: 0.0) - (held[it] ?: 0.0)) } * cost
            for ((s, v) in w) {
                val open = opens[s]?.get(d + 1) ?: continue
                val exit = opens[s]?.get(d + 2) ?: bars[s]?.get(d + 1)?.close ?: continue
                r += v * (exit / open - 1) - v * (bars[s]?.get(d + 1)?.funding ?: 0.0)
            }
            held = w
            equity *= 1 + r
            peak = maxOf(peak, equity)
            drawdown = maxOf(drawdown, (1 - equity / peak) * 100)
            val halted = risk.breach(equity, peak) != null
            report(Progress((d + 2) * DAY, equity, if (halted) 0 else w.size, drawdown, halted))
            if (halted) return
        }
    }
}
