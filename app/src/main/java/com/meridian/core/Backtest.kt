package com.meridian.core

import kotlin.math.max
import kotlin.math.min

data class Costs(val fee: Double = 0.0005, val slippage: Double = 0.0005, val fundingPer8h: Double = 0.0001)

/** One holding period in one coin, from flat to flat. */
data class Trade(val symbol: String, val time: Long, val pnl: Double)

data class Report(
    val returnPct: Double, val maxDrawdownPct: Double, val trades: List<Trade>,
    /** Return over the latest 365 days alone. */
    val lastYearPct: Double, val days: Int,
) {
    val winRate get() = if (trades.isEmpty()) 0.0 else trades.count { it.pnl > 0 } * 100.0 / trades.size
    val profitFactor: Double get() {
        val win = trades.filter { it.pnl > 0 }.sumOf { it.pnl }
        val loss = -trades.filter { it.pnl < 0 }.sumOf { it.pnl }
        return if (loss == 0.0) (if (win > 0) 99.0 else 0.0) else win / loss
    }
    /** A minimum bar, not proof of an edge. */
    val passes get() = failures.isEmpty()

    /** Why it did not pass, in plain words. Empty when it did. */
    val failures get() = listOfNotNull(
        "only ${trades.size} trades (needs 30)".takeIf { trades.size < 30 },
        "lost money".takeIf { returnPct <= 0 },
        "lost %.1f%% in the last year".format(-lastYearPct).takeIf { returnPct > 0 && lastYearPct <= 0 },
        "profit factor %.2f (needs 1.20)".format(profitFactor).takeIf { profitFactor < 1.2 },
        "drawdown %.0f%% (limit 15%%)".format(maxDrawdownPct).takeIf { maxDrawdownPct >= 15 })

    override fun toString() = "return %.1f%% | last year %.1f%% | max drawdown %.1f%% | %d trades | win %.0f%% | profit factor %.2f"
        .format(returnPct, lastYearPct, maxDrawdownPct, trades.size, winRate, profitFactor)
}

data class Coin(val symbol: String, var pnl: Double = 0.0, var trades: Int = 0, var wins: Int = 0)

/** Where the replay stands after one day. Coin pnl is in percent of the starting balance. */
data class Progress(val time: Long, val equity: Double, val wallet: Double, val open: Int, val drawdown: Double,
    val trades: Int, val wins: Int, val liquidations: Int, val coins: List<Coin>, val halted: String?)

object Backtest {
    /**
     * All coins share one account, as they do live. Decisions on the daily close, filled at the next open,
     * protective stops fill at the worse of stop or gap open. Funding is charged on every open position.
     * Scores the days from [from] to [to], at most the latest [window] of them.
     * [event] gets every order as it happens and [progress] the account after each day.
     * [halts] applies the live daily loss and drawdown halts, checked on the daily close.
     */
    fun portfolio(data: Map<String, List<Candle>>, risk: Risk, costs: Costs = Costs(), window: Int = 1095, start: Double = 10_000.0, traded: Set<String> = data.keys,
        from: Long = Long.MIN_VALUE, to: Long = Long.MAX_VALUE, halts: Boolean = false,
        event: (Long, String) -> Unit = { _, _ -> }, progress: (Progress) -> Unit = {}): Report {
        val bear = Trend.downtrend(requireNotNull(data[Trend.MARKET] ?: data.values.firstOrNull()))
        class Book(val symbol: String, val c: List<Candle>) {
            val t = Trend(c, bear)
            val index = c.indices.associateBy { c[it].openTime / Trend.DAY }
            var qty = 0.0; var last = 0.0; var pnl = 0.0; var since = 0L; var entry = 0.0
            var done = 0.0; var closed = 0; var won = 0
        }
        val books = data.filterKeys { it in traded }.map { Book(it.key, it.value) }
        val days = books.flatMap { it.index.keys }.distinct().filter { it in from..to }.sorted().takeLast(window)
        val trades = ArrayList<Trade>()
        val curve = ArrayList<Double>()
        var equity = start
        var peak = start
        var dd = 0.0
        var liquidations = 0
        // Binance takes whole leverage numbers; this is what decides the liquidation price
        val room1 = 1.0 / kotlin.math.ceil(risk.maxLeverage) - 0.005

        fun fill(b: Book, target: Double, price: Double, time: Long, why: String = "trend ended") {
            if (b.qty * target < 0) fill(b, 0.0, price, time) // long to short is two trades
            val delta = target - b.qty
            if (delta == 0.0) return
            val cost = Math.abs(delta) * price * (costs.fee + costs.slippage)
            equity -= cost; b.pnl -= cost
            val at = "%s at %s".format("%.0f USDT".format(Math.abs(target) * price), number(price))
            if (b.qty == 0.0) {
                b.since = time; b.entry = price
                event(time, "${b.symbol} ${if (target > 0) "bought" else "sold short"} $at")
            } else if (target != 0.0) {
                if (Math.abs(target) > Math.abs(b.qty)) b.entry = (b.entry * b.qty + price * delta) / target
                event(time, "${b.symbol} ${if (Math.abs(target) > Math.abs(b.qty)) "added, now" else "reduced to"} $at")
            }
            b.qty = target
            if (target == 0.0) {
                trades.add(Trade(b.symbol, b.since, b.pnl))
                b.done += b.pnl; b.closed++; if (b.pnl > 0) b.won++
                event(time, "${b.symbol} closed at ${number(price)} ($why) %+.2f USDT".format(b.pnl))
                b.pnl = 0.0
            }
        }
        fun mark(b: Book, price: Double) {
            val move = b.qty * (price - b.last)
            equity += move; b.pnl += move; b.last = price
        }

        for ((n, day) in days.withIndex()) {
            val dayStart = equity
            for (b in books) {
                val i = b.index[day] ?: continue
                val bar = b.c[i]
                if (b.qty != 0.0) mark(b, bar.open)
                b.last = bar.open
                if (i < Trend.WARMUP) continue
                val wanted = risk.weight(b.t.strength[i - 1], b.t.vol[i - 1], books.size)
                val exposure = books.sumOf { Math.abs(it.qty) * it.last }
                val room = max(0.0, equity * risk.maxLeverage - (exposure - Math.abs(b.qty) * bar.open))
                val target = Math.copySign(min(Math.abs(wanted) * equity, room), wanted) / bar.open
                if (risk.worthTrading(b.qty, target)) fill(b, target, bar.open, bar.openTime)
                if (b.qty != 0.0) {
                    val funding = Math.abs(b.qty) * bar.open * costs.fundingPer8h * 3
                    equity -= funding; b.pnl -= funding
                    val stop = b.t.stop[i - 1]
                    val long = b.qty > 0
                    val liq = b.entry * (1 - Math.signum(b.qty) * room1)
                    val stopped = stop > 0 && (if (long) bar.low <= stop else bar.high >= stop)
                    // The stop fills first unless it sits beyond the liquidation price or the day opens past it
                    val stopFirst = stopped && (if (long) stop > liq && bar.open > liq else stop < liq && bar.open < liq)
                    if (!stopFirst && (if (long) bar.low <= liq else bar.high >= liq)) {
                        // All the margin of this position is gone
                        mark(b, b.entry * (1 - Math.signum(b.qty) / kotlin.math.ceil(risk.maxLeverage)))
                        liquidations++
                        fill(b, 0.0, liq, bar.closeTime, "LIQUIDATED")
                    } else if (stopped) { val exit = if (long) min(bar.open, stop) else max(bar.open, stop); mark(b, exit); fill(b, 0.0, exit, bar.closeTime, "stop hit") }
                    else mark(b, bar.close)
                }
            }
            peak = max(peak, equity)
            dd = max(dd, (peak - equity) / peak)
            curve.add(equity)
            val halted = if (halts) risk.breach(equity, dayStart, peak) else null
            val last = n == days.lastIndex || halted != null || equity <= 0
            val time = (day + 1) * Trend.DAY
            if (last) for (b in books) if (b.qty != 0.0) fill(b, 0.0, b.last, time, halted ?: "end of test")
            if (last) { dd = max(dd, (peak - equity) / peak); curve[curve.lastIndex] = equity }
            progress(Progress(time, equity, equity - books.sumOf { it.pnl }, books.count { it.qty != 0.0 }, dd * 100,
                trades.size, books.sumOf { it.won }, liquidations,
                books.map { Coin(it.symbol, (it.done + it.pnl) / start * 100, it.closed, it.won) }.sortedByDescending { it.pnl }, halted))
            if (last) break
        }
        val yearAgo = if (curve.size > 365) curve[curve.size - 366] else start
        return Report((equity / start - 1) * 100, dd * 100, trades, (equity / yearAgo - 1) * 100, curve.size)
    }

    private fun number(v: Double) = if (v >= 100) "%.2f".format(v) else "%.5g".format(v)
}
