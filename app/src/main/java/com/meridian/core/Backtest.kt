package com.meridian.core

import kotlin.math.abs

interface History {
    fun universe(): Set<String>
    /** Daily candles opening in [start, end]. */
    fun daily(symbol: String, start: Long, end: Long): List<Candle>
    fun funding(symbol: String, start: Long, end: Long): List<Pair<Long, Double>>
}

data class Coin(val symbol: String, var pnl: Double = 0.0, var trades: Int = 0, var wins: Int = 0)

data class Progress(val time: Long, val equity: Double, val open: Int, val drawdown: Double, val halted: Boolean,
    val wallet: Double, val trades: Int, val wins: Int, val liquidations: Int, val coins: List<Coin>)

/**
 * Daily replay of Strategy.weights, accounted like meridian_momentum_backtest.py: decided on the close of day d,
 * held from the open of d+1 to the open of d+2, paying funding of d+1 and a cost on turnover.
 * Unlike the script it applies the bot's position size and drawdown halt, and liquidates isolated positions
 * (approximated from daily highs and lows). A trade runs from opening a coin until it is closed or flipped.
 */
class Backtest(
    private val history: History, private val risk: Risk, private val balance: Double,
    private val cancelled: () -> Boolean, private val report: (Progress) -> Unit,
    private val loading: (Int, String) -> Unit, private val cost: Double = 0.001,
    private val halts: Boolean = true, private val event: (Long, String) -> Unit = { _, _ -> },
) {
    fun run(fromDay: Long, toDay: Long) {
        val first = fromDay - Strategy.HISTORY
        val symbols = history.universe().filter(Strategy::tradable)
        val bars = HashMap<String, Map<Long, DayBar>>()
        val prices = HashMap<String, Map<Long, Candle>>()
        symbols.forEachIndexed { n, s ->
            check(!cancelled()) { "Stopped" }
            loading(n * 40 / symbols.size, "Prices: $s")
            val c = history.daily(s, first * DAY, (toDay + 3) * DAY - 1)
            if (c.isNotEmpty()) {
                bars[s] = c.associate { it.openTime / DAY to DayBar(it.close, it.quoteVolume, buyers = it.takerBuy / it.quoteVolume) }
                prices[s] = c.associateBy { it.openTime / DAY }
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
        for (d in fromDay - 17..toDay) {
            check(!cancelled()) { "Stopped" }
            if (d >= fromDay) roll(d)
            needed += Strategy.universe(window, d, 30)
            needed += Strategy.universe(window, d, 120)
        }
        needed.forEachIndexed { n, s ->
            check(!cancelled()) { "Stopped" }
            loading(40 + n * 60 / needed.size, "Funding: $s")
            val f = history.funding(s, (fromDay - Strategy.FUNDING_DAYS) * DAY, (toDay + 2) * DAY - 1)
                .groupBy { it.first / DAY }.mapValues { d -> d.value.sumOf { it.second } }
            bars[s] = bars.getValue(s).mapValues { (d, b) -> b.copy(funding = f[d] ?: 0.0) }
        }
        loading(100, "Testing")

        window.clear()
        for (d in first until fromDay) roll(d)
        var equity = balance
        var peak = balance
        var drawdown = 0.0
        val coins = HashMap<String, Coin>()
        val held = HashMap<String, Double>() // weight
        val open = HashMap<String, Double>() // pnl of the trade in progress
        val entry = HashMap<String, Double>()
        var trades = 0
        var wins = 0
        var liquidations = 0
        val memo = HashMap<Long, Map<String, Double>>()
        fun finish(s: String, time: Long) {
            val pnl = open.remove(s) ?: return
            entry.remove(s)
            val c = coins.getValue(s)
            c.trades++; trades++
            if (pnl > 0) { c.wins++; wins++ }
            event(time, "$s closed %+.2f USDT".format(pnl))
        }
        for (d in fromDay..toDay) {
            check(!cancelled()) { "Stopped" }
            roll(d)
            val w = Strategy.weights(window, d, memo).mapValues { it.value * risk.scale }
            val time = (d + 1) * DAY
            val start = equity
            for (s in (w.keys + held.keys).toList()) {
                val v = w[s] ?: 0.0
                val before = held[s] ?: 0.0
                val coin = coins.getOrPut(s) { Coin(s) }
                fun book(amount: Double) { equity += amount; coin.pnl += amount; open[s] = (open[s] ?: 0.0) + amount }
                if (before != 0.0 && before * v <= 0) { book(-abs(before) * cost * start); finish(s, time); held.remove(s) }
                if (v == 0.0) continue
                val isNew = s !in held
                book(-(if (isNew) abs(v) else abs(v - before)) * cost * start)
                val today = prices[s]?.get(d + 1) ?: continue
                if (isNew) { entry[s] = today.open; open.putIfAbsent(s, 0.0); event(time, "$s ${if (v > 0) "long" else "short"}") }
                held[s] = v
                val exit = prices[s]?.get(d + 2)?.open ?: today.close
                val at = entry.getValue(s)
                val room = 1.0 / risk.leverage - 0.005
                if (if (v > 0) today.low <= at * (1 - room) else today.high >= at * (1 + room)) {
                    // Lose what is left of the margin
                    val already = v * (today.open / at - 1)
                    book(-maxOf(0.0, abs(v) / risk.leverage + already) * start)
                    liquidations++; event(time, "$s LIQUIDATED"); finish(s, time); held.remove(s)
                    continue
                }
                book((v * (exit / today.open - 1) - v * (bars[s]?.get(d + 1)?.funding ?: 0.0)) * start)
            }
            peak = maxOf(peak, equity)
            drawdown = maxOf(drawdown, (1 - equity / peak) * 100)
            val halted = halts && risk.breach(equity, peak) != null
            if (halted) held.keys.toList().forEach { finish(it, time) }
            report(Progress((d + 2) * DAY, equity, held.size, drawdown, halted, equity - open.values.sum(), trades, wins, liquidations,
                coins.values.map { it.copy(pnl = it.pnl / balance * 100) }.sortedByDescending { it.pnl }))
            if (halted || equity <= 0) return
        }
    }
}
