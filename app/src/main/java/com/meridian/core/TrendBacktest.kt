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

object TrendBacktest {
    /**
     * All coins share one account, as they do live. Decisions on the daily close, filled at the next open,
     * protective stops fill at the worse of stop or gap open. Funding is charged on every open position.
     * Scores the latest [window] days.
     */
    fun portfolio(data: Map<String, List<Candle>>, risk: TrendRisk, costs: Costs = Costs(), window: Int = 1095, start: Double = 10_000.0, traded: Set<String> = data.keys): Report {
        val bear = Trend.downtrend(requireNotNull(data[Trend.MARKET] ?: data.values.firstOrNull()))
        class Book(val symbol: String, val c: List<Candle>) {
            val t = Trend(c, bear)
            val index = c.indices.associateBy { c[it].openTime / Trend.DAY }
            var qty = 0.0; var last = 0.0; var pnl = 0.0; var since = 0L
        }
        val books = data.filterKeys { it in traded }.map { Book(it.key, it.value) }
        val days = books.flatMap { it.index.keys }.distinct().sorted().takeLast(window)
        val trades = ArrayList<Trade>()
        val curve = ArrayList<Double>()
        var equity = start
        var peak = start
        var dd = 0.0

        fun fill(b: Book, target: Double, price: Double, time: Long) {
            if (b.qty * target < 0) fill(b, 0.0, price, time) // long to short is two trades
            val delta = target - b.qty
            val cost = Math.abs(delta) * price * (costs.fee + costs.slippage)
            equity -= cost; b.pnl -= cost
            if (b.qty == 0.0 && target != 0.0) b.since = time
            b.qty = target
            if (target == 0.0) { trades.add(Trade(b.symbol, b.since, b.pnl)); b.pnl = 0.0 }
        }
        fun mark(b: Book, price: Double) {
            val move = b.qty * (price - b.last)
            equity += move; b.pnl += move; b.last = price
        }

        for (day in days) {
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
                    if (stop > 0 && (if (long) bar.low <= stop else bar.high >= stop)) { val exit = if (long) min(bar.open, stop) else max(bar.open, stop); mark(b, exit); fill(b, 0.0, exit, bar.closeTime) }
                    else mark(b, bar.close)
                }
            }
            peak = max(peak, equity)
            dd = max(dd, (peak - equity) / peak)
            curve.add(equity)
        }
        for (b in books) if (b.qty != 0.0) fill(b, 0.0, b.last, 0L)
        if (curve.isNotEmpty()) curve[curve.lastIndex] = equity
        val yearAgo = if (curve.size > 365) curve[curve.size - 366] else start
        return Report((equity / start - 1) * 100, dd * 100, trades, (equity / yearAgo - 1) * 100, curve.size)
    }
}

val DEFAULT_SYMBOLS = listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT", "XRPUSDT", "TRXUSDT", "DOGEUSDT", "ZECUSDT", "ADAUSDT", "BCHUSDT")

/** V6 position sizing for the trend screens. It never sizes a live order. */
data class TrendRisk(val riskPerTrade: Double = 0.005, val maxLeverage: Double = 2.0) {
    fun weight(strength: Double, vol: Double, symbols: Int): Double {
        if (strength == 0.0 || vol <= 0) return 0.0
        val scale = riskPerTrade / 0.005
        return Math.signum(strength) * min(Math.abs(strength) * scale * 0.30 / max(symbols, 10) / vol, 0.15 * scale)
    }

    fun worthTrading(current: Double, target: Double) =
        if (current == 0.0 || target == 0.0 || current * target < 0) current != target else Math.abs(target - current) > 0.2 * target
}
