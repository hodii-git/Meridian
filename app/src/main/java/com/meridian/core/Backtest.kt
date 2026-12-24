package com.meridian.core

import kotlin.math.max
import kotlin.math.min

data class Costs(val fee: Double = 0.0005, val slippage: Double = 0.0005, val fundingPer8h: Double = 0.0001)

data class Trade(val time: Long, val side: Side, val pnl: Double, val r: Double)

data class Report(val returnPct: Double, val maxDrawdownPct: Double, val trades: List<Trade>) {
    val winRate get() = if (trades.isEmpty()) 0.0 else trades.count { it.pnl > 0 } * 100.0 / trades.size
    val profitFactor: Double get() {
        val win = trades.filter { it.pnl > 0 }.sumOf { it.pnl }
        val loss = -trades.filter { it.pnl < 0 }.sumOf { it.pnl }
        return if (loss == 0.0) (if (win > 0) 99.0 else 0.0) else win / loss
    }
    val avgR get() = if (trades.isEmpty()) 0.0 else trades.sumOf { it.r } / trades.size
    /** A minimum bar, not proof of an edge. */
    val passes get() = trades.size >= 30 && returnPct > 0 && profitFactor >= 1.2 && maxDrawdownPct < 25

    /** Why it did not pass, in plain words. Empty when it did. */
    val failures get() = listOfNotNull(
        "only ${trades.size} trades (needs 30)".takeIf { trades.size < 30 },
        "lost money".takeIf { returnPct <= 0 },
        "profit factor %.2f (needs 1.20)".format(profitFactor).takeIf { profitFactor < 1.2 },
        "drawdown %.0f%% (limit 25%%)".format(maxDrawdownPct).takeIf { maxDrawdownPct >= 25 })

    override fun toString() = "return %.1f%% | max drawdown %.1f%% | %d trades | win %.0f%% | profit factor %.2f | avg %.2fR"
        .format(returnPct, maxDrawdownPct, trades.size, winRate, profitFactor, avgR)
}

object Backtest {
    /**
     * Single symbol. Signals on close, fills on the next open, stops fill at the worse of stop or gap open.
     * Funding is charged as a cost on both sides (pessimistic). Trades only entries with index in [from, to).
     */
    fun run(c: List<Candle>, p: Params, risk: Risk, costs: Costs = Costs(), from: Int = 0, to: Int = c.size, start: Double = 10_000.0): Report {
        val s = Series(c, p)
        var equity = start
        var peak = start
        var dd = 0.0
        val trades = ArrayList<Trade>()
        var side: Side? = null
        var entry = 0.0; var stop = 0.0; var qty = 0.0; var best = 0.0; var funding = 0.0; var riskCash = 0.0

        fun close(price: Double, time: Long) {
            val sd = side!!
            val exit = price * (1 - sd.sign * costs.slippage)
            val pnl = sd.sign * (exit - entry) * qty - (entry + exit) * qty * costs.fee - funding
            equity += pnl
            trades.add(Trade(time, sd, pnl, if (riskCash > 0) pnl / riskCash else 0.0))
            side = null
        }

        for (i in max(from, 1) until min(to, c.size)) {
            val bar = c[i]
            if (side == null) {
                val sig = s.signal(i - 1)
                if (sig != null) {
                    val e = bar.open * (1 + sig.sign * costs.slippage)
                    val st = s.initialStop(sig, e, i - 1)
                    val q = risk.size(equity, e, st)
                    if (q > 0) { side = sig; entry = e; stop = st; qty = q; best = e; funding = 0.0; riskCash = equity * risk.riskPerTrade }
                }
            }
            val sd = side
            if (sd != null) {
                funding += bar.open * qty * costs.fundingPer8h * (bar.closeTime - bar.openTime + 1) / 28_800_000.0
                val hit = if (sd == Side.LONG) bar.low <= stop else bar.high >= stop
                if (hit) close(if (sd == Side.LONG) min(bar.open, stop) else max(bar.open, stop), bar.closeTime)
                else {
                    best = if (sd == Side.LONG) max(best, bar.high) else min(best, bar.low)
                    stop = s.trail(sd, stop, best, i)
                }
            }
            val mark = equity + (side?.let { it.sign * (bar.close - entry) * qty - funding } ?: 0.0)
            peak = max(peak, mark)
            dd = max(dd, (peak - mark) / peak)
        }
        if (side != null) { val last = c[min(to, c.size) - 1]; close(last.close, last.closeTime) }
        return Report((equity / start - 1) * 100, dd * 100, trades)
    }

    val grid = listOf(20, 40, 60).flatMap { e -> listOf(2.0, 2.5, 3.0).flatMap { st -> listOf(3.0, 4.0).map { tr -> Params(entryLen = e, stopAtr = st, trailAtr = tr) } } }

    /**
     * Walk-forward: pick parameters on a training window, score them on the NEXT unseen window, roll on.
     * Only the unseen windows are reported.
     */
    fun walkForward(c: List<Candle>, risk: Risk, costs: Costs = Costs(), train: Int = 2190, test: Int = 540, progress: (Int, Int) -> Unit = { _, _ -> }): Pair<Report, Params> {
        require(c.size >= train + test) { "Need at least ${train + test} candles, have ${c.size}" }
        var equityFactor = 1.0
        var peak = 1.0
        var worst = 0.0
        val trades = ArrayList<Trade>()
        var at = train
        fun bestOn(a: Int, b: Int) = grid.maxByOrNull { p ->
            val r = run(c, p, risk, costs, a, b)
            if (r.trades.size < 10) -1e9 else r.returnPct / (r.maxDrawdownPct + 1)
        }!!
        val windows = (c.size - train + test - 1) / test
        var done = 0
        while (at < c.size) {
            progress(++done, windows)
            val end = min(at + test, c.size)
            val r = run(c, bestOn(at - train, at), risk, costs, at, end)
            // Conservative joined drawdown: each window's drawdown measured from the running peak
            worst = max(worst, 1 - equityFactor * (1 - r.maxDrawdownPct / 100) / peak)
            equityFactor *= 1 + r.returnPct / 100
            peak = max(peak, equityFactor)
            trades.addAll(r.trades)
            at = end
        }
        return Report((equityFactor - 1) * 100, worst * 100, trades) to bestOn(c.size - train, c.size)
    }
}
