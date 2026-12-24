package com.meridian.core

import kotlin.math.max
import kotlin.math.min

private const val STEP = 120_000L
private const val DAY = 86_400_000L
private const val FEE = 0.0005
private const val SLIP = 0.0005
private const val STOP_SLIP = 0.005

/** Historical data. end is inclusive and refers to candle open times. */
interface History {
    fun universe(): Map<String, Long>
    fun twoHour(symbol: String, start: Long, end: Long): List<Candle>
    fun oneMinute(symbol: String, start: Long, end: Long): List<Candle>
    fun funding(symbol: String, start: Long, end: Long): List<Pair<Long, Double>>
}

data class Progress(val time: Long, val wallet: Double, val equity: Double, val open: Int, val trades: Int,
    val wins: Int, val liquidations: Int, val drawdown: Double)

fun twoMinutes(c: List<Candle>): List<Candle> = c.groupBy { it.openTime / STEP }.values.map { g ->
    Candle(g.first().openTime / STEP * STEP, g.first().open, g.maxOf { it.high }, g.minOf { it.low }, g.last().close, g.last().closeTime)
}

class Backtest(
    private val data: History, private val model: Model, private val risk: Risk, private val start: Double,
    private val halts: Boolean, private val cancelled: () -> Boolean,
    private val event: (Long, String) -> Unit, private val progress: (Progress) -> Unit,
    /** Share of the whole test that is done, 0 to 100, and what is happening. */
    private val loading: (Int, String) -> Unit = { _, _ -> },
) {
    private class Trade(val symbol: String, val since: Long, val entry: Double, val qty: Double, val margin: Double,
        val stop: Double, val liq: Double, val path: Map<Long, Candle>, val funding: ArrayDeque<Pair<Long, Double>>) {
        var mark = entry
        var fees = 0.0
        var funded = 0.0
    }

    private var wallet = start
    private val open = LinkedHashMap<String, Trade>()
    private var trades = 0
    private var wins = 0
    private var liquidations = 0
    private var peak = start
    private var drawdown = 0.0
    private var halted = false
    private var day = 0L
    private var dayStart = start

    private fun equity() = wallet + open.values.sumOf { (it.entry - it.mark) * it.qty }

    private fun close(t: Trade, time: Long, price: Double, why: String) {
        val liquidated = why == "LIQUIDATED"
        // Isolated margin: a liquidation loses exactly the margin, and no exit can lose more
        val pnl = if (liquidated) -t.margin else max((t.entry - price) * t.qty - price * t.qty * FEE, -t.margin)
        wallet += pnl
        open.remove(t.symbol)
        trades++
        val net = pnl - t.fees + t.funded
        if (net > 0) wins++
        if (liquidated) liquidations++
        event(time, "${t.symbol} $why %+.2f | balance %.2f".format(net, equity()))
    }

    /** Runs from [from] up to but not including [to]. */
    fun run(from: Long, to: Long) {
        val listed = data.universe()
        var time = from / BAR * BAR
        var btc = data.twoHour(MARKET, time - Exhaustion.BTC_BARS * BAR, time - BAR)
        while (time < to && !cancelled()) {
            // 30 days of 2 hour candles at a time, so a long test fits in a phone's memory
            val end = min(time + 30 * DAY, to)
            val bars = HashMap<String, List<Candle>>()
            val first = time
            val total = (to - from).toDouble()
            // Downloading is the first half of each block, replaying it the second
            fun percent(done: Double) = (done * 100 / total).toInt().coerceIn(0, 100)
            var n = 0
            for ((symbol, since) in listed) {
                if (cancelled()) return
                loading(percent(first - from + (end - first) * 0.5 * n / listed.size), "Downloading prices: ${++n} of ${listed.size} coins")
                if (since >= end) continue
                val c = data.twoHour(symbol, time - Exhaustion.BARS * BAR, end - BAR)
                if (c.isNotEmpty()) bars[symbol] = c
            }
            btc = (btc + data.twoHour(MARKET, time, end - BAR)).distinctBy { it.openTime }
            while (time < end && !cancelled() && wallet > 0) {
                if (!halted) enter(time, to, listed, bars, btc)
                walk(time, min(time + BAR, to))
                report(min(time + BAR, to))
                loading(percent(first - from + (end - first) * 0.5 + (time + BAR - first) * 0.5), "Replaying trades")
                time += BAR
            }
            btc = btc.takeLast(Exhaustion.BTC_BARS)
            if (wallet <= 0) break
        }
        if (cancelled()) return
        for (t in open.values.toList()) close(t, min(time, to), t.mark * (1 + SLIP), "closed at test end")
        report(min(time, to))
    }

    private fun report(time: Long) = progress(Progress(time, wallet, equity(), open.size, trades, wins, liquidations, drawdown * 100))

    /** Acts on the candle that closed at [now], as the live bot does. */
    private fun enter(now: Long, to: Long, listed: Map<String, Long>, bars: Map<String, List<Candle>>, btc: List<Candle>) {
        val last = now - BAR
        val market = btc.filter { it.openTime <= last }.takeLast(Exhaustion.BTC_BARS)
        if (market.size < 1200 || market.last().openTime != last) return
        val view = HashMap<String, List<Candle>>()
        for ((symbol, c) in bars) {
            val i = c.binarySearchBy(last) { it.openTime }
            if (i >= 0) view[symbol] = c.subList(max(0, i + 1 - Exhaustion.BARS), i + 1)
        }
        for (s in Exhaustion.scan(model, view, market, listed)) {
            if (open.size >= Engine.MAX_OPEN) break
            if (s.symbol in open) continue
            val equity = equity()
            val notional = equity * risk.size
            if (notional < 5 || open.values.sumOf { it.qty * it.mark } + notional > equity * risk.maxExposure) continue
            // Margin already tied up cannot be used twice
            if (open.values.sumOf { it.margin } + notional / risk.leverage > wallet) continue
            val until = now + Engine.HOLD
            val path = twoMinutes(data.oneMinute(s.symbol, now, min(until, to) - 1))
            val first = path.firstOrNull()?.takeIf { it.openTime == now } ?: continue
            val entry = first.open * (1 - SLIP)
            val liq = risk.liquidation(entry)
            val t = Trade(s.symbol, now, entry, notional / entry, notional / risk.leverage,
                min(entry * (1 + Engine.STOP), entry + (liq - entry) * 0.8), liq, path.associateBy { it.openTime },
                ArrayDeque(data.funding(s.symbol, now + 1, min(until, to))))
            t.fees = notional * FEE
            wallet -= t.fees
            open[s.symbol] = t
            event(now, "${s.symbol} SHORT %.2f USDT at %s | balance %.2f".format(notional, entry.toBigDecimal().round(java.math.MathContext(6)).toPlainString(), equity()))
        }
    }

    private fun walk(a: Long, b: Long) {
        var time = a
        while (time < b) {
            for (t in open.values.toList()) {
                while (t.funding.isNotEmpty() && t.funding.first().first <= time) {
                    val paid = t.funding.removeFirst().second * t.qty * t.mark
                    wallet += paid; t.funded += paid
                }
                val c = t.path[time]
                if (c != null) {
                    val target = t.entry * (1 - Engine.TARGET)
                    // The worst outcome is assumed when one candle reaches more than one level
                    if (c.high >= t.liq) close(t, time, t.liq, "LIQUIDATED")
                    else if (c.high >= t.stop) close(t, time, max(t.stop, c.open) * (1 + STOP_SLIP), "stop")
                    else if (c.low <= target) close(t, time, min(target, c.open) * (1 + SLIP), "target")
                    else t.mark = c.close
                }
                if (t.symbol in open && time + STEP >= t.since + Engine.HOLD) close(t, time + STEP, t.mark * (1 + SLIP), "48h exit")
            }
            val equity = equity()
            if (time / DAY != day) { day = time / DAY; dayStart = equity }
            peak = max(peak, equity)
            drawdown = max(drawdown, 1 - equity / peak)
            if (halts && !halted) risk.breach(equity, dayStart, peak)?.let {
                halted = true
                for (t in open.values.toList()) close(t, time, t.mark * (1 + SLIP), "closed by halt")
                event(time, "HALTED: $it. No more trades")
            }
            time += STEP
        }
    }
}
