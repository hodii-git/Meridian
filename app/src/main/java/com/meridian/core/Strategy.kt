package com.meridian.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class Candle(val openTime: Long, val open: Double, val high: Double, val low: Double, val close: Double, val closeTime: Long)

data class Params(val entryLen: Int = 40, val trendLen: Int = 200, val atrLen: Int = 14, val stopAtr: Double = 2.5, val trailAtr: Double = 3.5) {
    val warmup get() = max(max(entryLen, trendLen), atrLen) + 1
}

enum class Side(val sign: Int) { LONG(1), SHORT(-1) }

/** Donchian breakout with an EMA trend filter and an ATR trailing stop. Shared by live trading and backtest. */
class Series(val candles: List<Candle>, val p: Params) {
    val ema = DoubleArray(candles.size)
    val atr = DoubleArray(candles.size)

    init {
        val k = 2.0 / (p.trendLen + 1)
        for (i in candles.indices) {
            val c = candles[i]
            ema[i] = if (i == 0) c.close else ema[i - 1] + k * (c.close - ema[i - 1])
            val prev = if (i == 0) c.close else candles[i - 1].close
            val tr = max(c.high - c.low, max(abs(c.high - prev), abs(c.low - prev)))
            // Wilder smoothing, seeded with a running mean
            val n = min(i + 1, p.atrLen)
            atr[i] = if (i == 0) tr else atr[i - 1] + (tr - atr[i - 1]) / n
        }
    }

    /** Signal formed when candle i CLOSES. Uses only data up to i. */
    fun signal(i: Int): Side? {
        if (i < p.warmup) return null
        var hi = -Double.MAX_VALUE
        var lo = Double.MAX_VALUE
        for (j in i - p.entryLen until i) { hi = max(hi, candles[j].high); lo = min(lo, candles[j].low) }
        val c = candles[i].close
        return when {
            c > hi && c > ema[i] -> Side.LONG
            c < lo && c < ema[i] -> Side.SHORT
            else -> null
        }
    }

    /** Prices the NEXT candle close must beat to signal: (above for long, below for short). */
    fun breakoutLevels(i: Int): Pair<Double, Double> {
        val window = candles.subList(max(0, i + 1 - p.entryLen), i + 1)
        return window.maxOf { it.high } to window.minOf { it.low }
    }

    fun initialStop(side: Side, entry: Double, i: Int) = entry - side.sign * p.stopAtr * atr[i]

    /** Chandelier trail from the best price since entry. The stop only ever tightens. */
    fun trail(side: Side, current: Double, best: Double, i: Int): Double {
        val t = best - side.sign * p.trailAtr * atr[i]
        return if (side == Side.LONG) max(current, t) else min(current, t)
    }
}
