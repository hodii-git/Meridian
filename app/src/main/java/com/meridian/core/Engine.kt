package com.meridian.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

interface Store {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

data class Config(
    val symbols: List<String> = listOf("BTCUSDT", "ETHUSDT"),
    val interval: String = "4h",
    val params: Map<String, Params> = emptyMap(),
    val risk: Risk = Risk(),
)

/**
 * The exchange is the source of truth. Every cycle reconciles from it, so a restart, crash or lost
 * reply cannot leave the bot with a wrong picture. Invariant: no open position without a stop.
 * The engine manages ANY position on its configured symbols.
 */
class Engine(private val ex: Exchange, private val store: Store, private val cfg: Config, private val log: (String) -> Unit) {
    private val prepared = HashSet<String>()

    val halted: String? get() = store.get("halted")

    @Synchronized
    fun cycle(): String {
        val equity = ex.equity()
        val day = (ex.now() / 86_400_000).toString()
        if (store.get("day") != day) { store.put("day", day); store.put("dayStart", "$equity") }
        val peak = max(store.get("peak")?.toDouble() ?: equity, equity)
        store.put("peak", "$peak")
        val dayStart = store.get("dayStart")?.toDouble() ?: equity
        cfg.risk.breach(equity, dayStart, peak)?.let { if (halted == null) { log(it); kill(it) } }
        // While halted, keep retrying the flatten until nothing is left open
        halted?.let { flatten(); return "HALTED: $it | equity %.2f".format(equity) }

        for (symbol in cfg.symbols) {
            try { manage(symbol, equity) }
            catch (e: Exception) { log("$symbol: ${e.message}") }
        }
        return "Running | equity %.2f | today %+.2f%% | open %d".format(equity, (equity / dayStart - 1) * 100, ex.positions().size)
    }

    private fun manage(symbol: String, equity: Double) {
        if (symbol !in prepared) {
            // Do not change margin settings under an existing position
            if (ex.positions().none { it.symbol == symbol }) {
                ex.prepare(symbol, kotlin.math.ceil(cfg.risk.maxLeverage).toInt())
                prepared.add(symbol)
            }
        }
        val p = cfg.params[symbol] ?: Params()
        val candles = ex.candles(symbol, cfg.interval, 1000)
        if (candles.size <= p.warmup) return
        val s = Series(candles, p)
        val i = candles.lastIndex
        val pos = ex.positions().firstOrNull { it.symbol == symbol }
        if (pos != null) protect(symbol, pos, s, i) else enter(symbol, s, i, equity)
    }

    private fun protect(symbol: String, pos: Position, s: Series, i: Int) {
        val side = if (pos.amount > 0) Side.LONG else Side.SHORT
        val f = ex.filters(symbol)
        val qty = floorTo(abs(pos.amount), f.step)
        // Only trust prices seen after entry
        val since = store.get("$symbol.since")?.toLong() ?: ex.now().also { store.put("$symbol.since", "$it") }
        var best = store.get("$symbol.best")?.toDouble() ?: pos.entry
        for (c in s.candles) if (c.closeTime >= since) best = if (side == Side.LONG) max(best, c.high) else min(best, c.low)
        store.put("$symbol.best", "$best")

        val all = ex.stops(symbol)
        val mine = all.filter { it.side == side }
        val current = if (side == Side.LONG) mine.maxOfOrNull { it.trigger } else mine.minOfOrNull { it.trigger }
        val base = current ?: s.initialStop(side, pos.entry, i)
        val wanted = s.trail(side, base, best, i)
        val move = current == null || (wanted - current) * side.sign > 0.1 * s.atr[i]
        if (!move) return

        val breached = if (side == Side.LONG) pos.mark <= wanted else pos.mark >= wanted
        if (breached) { log("$symbol: price is past the stop, closing"); close(symbol, pos); return }
        try {
            // New stop goes on before the old one comes off
            ex.placeStop(symbol, side, qty, floorTo(wanted, f.tick))
            log("$symbol: stop set at ${floorTo(wanted, f.tick)}")
        } catch (e: Exception) {
            log("$symbol: stop rejected (${e.message})")
            if (ex.stops(symbol).none { it.side == side }) { log("$symbol: unprotected, closing"); close(symbol, pos) }
            return
        }
        all.forEach { ex.cancelStop(it.id) }
    }

    private fun enter(symbol: String, s: Series, i: Int, equity: Double) {
        if (store.get("$symbol.since") != null) log("$symbol: position closed")
        store.put("$symbol.since", null)
        store.put("$symbol.best", null)
        if (ex.stops(symbol).isNotEmpty()) ex.cancelAll(symbol) // leftovers

        val side = s.signal(i) ?: return
        val bar = s.candles[i]
        if (store.get("$symbol.signal") == "${bar.closeTime}") return // act once per candle
        if (ex.now() - bar.closeTime > 15 * 60_000) return // too old: the backtest enters right after the close
        val open = ex.positions()
        if (open.size >= cfg.risk.maxPositions) return
        val price = ex.price(symbol)
        if ((price - bar.close) * side.sign > 0.5 * s.atr[i]) { log("$symbol: price ran away, skipping signal"); store.put("$symbol.signal", "${bar.closeTime}"); return }
        val f = ex.filters(symbol)
        val stop = s.initialStop(side, price, i)
        val exposure = open.sumOf { abs(it.amount) * it.mark }
        val qtyText = floorTo(cfg.risk.size(equity, price, stop, exposure), f.step)
        val qty = qtyText.toDouble()
        if (qty < f.minQty || qty * price < f.minNotional) { log("$symbol: account too small for this trade within the risk limit"); store.put("$symbol.signal", "${bar.closeTime}"); return }

        // Recorded BEFORE sending, so a timeout can never cause a second order
        store.put("$symbol.signal", "${bar.closeTime}")
        store.put("$symbol.since", "${ex.now()}")
        var failure: Exception? = null
        try { ex.market(symbol, side == Side.LONG, qtyText, false) } catch (e: Exception) { failure = e }
        val pos = ex.positions().firstOrNull { it.symbol == symbol }
        if (pos == null) { log("$symbol: entry not filled ${failure?.message ?: ""}"); return }
        log("$symbol: ${side.name} $qtyText at ${pos.entry}")
        protect(symbol, pos, s, i)
    }

    private fun close(symbol: String, pos: Position) {
        ex.market(symbol, pos.amount < 0, floorTo(abs(pos.amount), ex.filters(symbol).step), true)
        ex.cancelAll(symbol)
    }

    /** Manual close of one position from the app. */
    @Synchronized
    fun closeSymbol(symbol: String) {
        val pos = ex.positions().firstOrNull { it.symbol == symbol } ?: return
        close(symbol, pos)
        log("$symbol: closed by you")
    }

    /** Emergency stop: halt first, then close everything on the configured symbols. */
    @Synchronized
    fun kill(reason: String = "Kill switch") {
        store.put("halted", reason)
        flatten()
    }

    private fun flatten() {
        for (symbol in cfg.symbols) {
            try {
                val pos = ex.positions().firstOrNull { it.symbol == symbol }
                if (pos != null) { close(symbol, pos); log("$symbol: closed") }
                else if (ex.stops(symbol).isNotEmpty()) ex.cancelAll(symbol)
            } catch (e: Exception) { log("$symbol: CLOSE FAILED, check Binance now. ${e.message}") }
        }
    }

    fun resume() {
        store.put("halted", null)
        store.put("peak", null)
        store.put("day", null)
    }
}
