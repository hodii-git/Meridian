package com.meridian.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

interface Store {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

val DEFAULT_SYMBOLS = listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT", "XRPUSDT", "TRXUSDT", "DOGEUSDT", "ZECUSDT", "ADAUSDT", "BCHUSDT")

data class Config(
    val symbols: List<String> = DEFAULT_SYMBOLS,
    val risk: Risk = Risk(),
)

/**
 * The exchange is the source of truth. Every cycle reconciles from it, so a restart, crash or lost
 * reply cannot leave the bot with a wrong picture. Invariant: no open position without a stop.
 * The engine manages ANY position on its configured symbols.
 */
class Engine(private val ex: Exchange, private val store: Store, private val cfg: Config, private val log: (String) -> Unit) {
    private val prepared = HashSet<String>()
    private val cache = HashMap<String, Trend>()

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
        val trend = trend(symbol) ?: return
        val i = trend.candles.lastIndex
        var pos = ex.positions().firstOrNull { it.symbol == symbol }
        // Long only: a short on a managed symbol has no rule to run it
        if (pos != null && pos.amount < 0) { log("$symbol: closing short, this strategy only buys"); close(symbol, pos); return }

        val day = "${trend.candles[i].closeTime}"
        if (store.get("$symbol.day") != day) rebalance(symbol, trend, i, pos, equity, day)
        pos = ex.positions().firstOrNull { it.symbol == symbol }
        if (pos != null) protect(symbol, pos, trend.stop[i])
        else if (ex.stops(symbol).isNotEmpty()) ex.cancelAll(symbol) // leftovers
    }

    /** Daily candles only change once a day, so they are fetched once a day. */
    private fun trend(symbol: String): Trend? {
        val old = cache[symbol]
        if (old != null && ex.now() < old.candles.last().closeTime + Trend.DAY) return old
        val candles = ex.candles(symbol, "1d", 500)
        if (candles.size <= Trend.WARMUP) { log("$symbol: not enough history"); return null }
        return Trend(candles).also { cache[symbol] = it }
    }

    /** Once per daily close: move the position to its target. */
    private fun rebalance(symbol: String, trend: Trend, i: Int, pos: Position?, equity: Double, day: String) {
        val price = ex.price(symbol)
        val held = pos?.amount ?: 0.0
        val exposure = ex.positions().filter { it.symbol != symbol }.sumOf { abs(it.amount) * it.mark }
        val room = max(0.0, equity * cfg.risk.maxLeverage - exposure)
        var target = min(cfg.risk.weight(trend.strength[i], trend.vol[i], cfg.symbols.size) * equity, room) / price
        if (price <= trend.stop[i]) target = 0.0
        // Selling is always allowed. Buying only soon after the close, as the backtest does.
        if (target > held && ex.now() - trend.candles[i].closeTime > BUY_WINDOW) target = held
        if (!cfg.risk.worthTrading(held, target)) { store.put("$symbol.day", day); return }

        val f = ex.filters(symbol)
        if (target == 0.0) {
            close(symbol, pos!!) // marked only on success: a failed exit is retried next cycle
            store.put("$symbol.day", day)
            log("$symbol: sold, trend ended")
            return
        }
        val buy = target > held
        val qtyText = floorTo(abs(target - held), f.step)
        val qty = qtyText.toDouble()
        if (qty < f.minQty || (buy && qty * price < f.minNotional)) {
            if (buy) log("$symbol: position of %.0f USDT is under Binance's minimum, skipped".format(qty * price))
            store.put("$symbol.day", day)
            return
        }
        // Recorded BEFORE sending, so a timeout can never cause a second order
        store.put("$symbol.day", day)
        var failure: Exception? = null
        try { ex.market(symbol, buy, qtyText, !buy) } catch (e: Exception) { failure = e }
        log("$symbol: ${if (buy) "bought" else "sold"} $qtyText" + (failure?.let { " (reply lost or rejected: ${it.message})" } ?: ""))
        store.put("$symbol.stop", null) // size changed, so the stop must be replaced
    }

    private fun protect(symbol: String, pos: Position, level: Double) {
        val f = ex.filters(symbol)
        val all = ex.stops(symbol)
        val current = all.filter { it.side == Side.LONG }.maxOfOrNull { it.trigger }
        // A position opened by hand in a coin with no trend still gets a stop
        val wantedRaw = if (level > 0) level else current ?: (pos.entry * 0.9)
        val wanted = floorTo(wantedRaw, f.tick)
        val qty = floorTo(abs(pos.amount), f.step)
        val tag = "$qty@$wanted"
        if (current != null && store.get("$symbol.stop") == tag) return

        if (pos.mark <= wanted.toDouble()) { log("$symbol: price is past the stop, closing"); close(symbol, pos); return }
        try {
            // New stop goes on before the old one comes off
            ex.placeStop(symbol, Side.LONG, qty, wanted)
            log("$symbol: stop set at $wanted")
        } catch (e: Exception) {
            log("$symbol: stop rejected (${e.message})")
            if (ex.stops(symbol).none { it.side == Side.LONG }) { log("$symbol: unprotected, closing"); close(symbol, pos) }
            return
        }
        all.forEach { ex.cancelStop(it.id) }
        store.put("$symbol.stop", tag)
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

    private companion object { const val BUY_WINDOW = 6 * 3_600_000L }
}
